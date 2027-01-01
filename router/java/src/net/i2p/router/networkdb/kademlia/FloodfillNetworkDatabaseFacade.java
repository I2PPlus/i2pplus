package net.i2p.router.networkdb.kademlia;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.crypto.SigType;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Destination;
import net.i2p.stat.RateConstants;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.DatabaseLookupMessage;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.data.router.RouterKeyGenerator;
import net.i2p.router.CommSystemFacade.Status;
import net.i2p.router.Job;
import net.i2p.router.JobImpl;
import net.i2p.router.NetworkDatabaseFacade;
import net.i2p.router.OutNetMessage;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.peermanager.DBHistory;
import net.i2p.router.peermanager.PeerProfile;
import net.i2p.stat.Rate;
import net.i2p.stat.RateStat;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.SystemVersion;
import net.i2p.util.VersionComparator;

/**
 * <p>The Kademlia network database, using floodfill participants as the only storage tier.
 */
public class FloodfillNetworkDatabaseFacade extends KademliaNetworkDatabaseFacade {
    /** <p>Floodfill capability flag. */
    public static final char CAPABILITY_FLOODFILL = 'f';
    /** <p>Unreachable capability flag. */
    public static final char CAPABILITY_UNREACHABLE = 'U';
    /** <p>Bandwidth 12 Kbps capability flag. */
    public static final char CAPABILITY_BW12 = 'K';
    /** <p>Bandwidth 32 Kbps capability flag. */
    public static final char CAPABILITY_BW32 = 'L';
    /** <p>Bandwidth 64 Kbps capability flag. */
    public static final char CAPABILITY_BW64 = 'M';
    /** <p>Bandwidth 128 Kbps capability flag. */
    public static final char CAPABILITY_BW128 = 'N';
    /** <p>Bandwidth 256 Kbps capability flag. */
    public static final char CAPABILITY_BW256 = 'O';
    /** <p>Bandwidth 512 Kbps capability flag. */
    public static final char CAPABILITY_BW512 = 'P';
    /** <p>Unlimited bandwidth capability flag. */
    public static final char CAPABILITY_BW_UNLIMITED = 'X';
    /** <p>Moderate congestion capability flag. */
    public static final char CAPABILITY_CONGESTION_MODERATE = 'D';
    /** <p>Severe congestion capability flag. */
    public static final char CAPABILITY_CONGESTION_SEVERE = 'E';
    /** <p>No tunnels capability flag. */
    public static final char CAPABILITY_NO_TUNNELS = 'G';
    /** <p>Active flood queries keyed by search hash. */
    private final ConcurrentHashMap<Hash, FloodSearchJob> _activeFloodQueries;
    /** <p>Whether this router is currently floodfill-enabled. */
    private volatile boolean _floodfillEnabled;
    /** <p>Hashes whose verification is in progress. */
    private final Set<Hash> _verifiesInProgress;

    /** <p>Throttles excessive flood operations. */
    private FloodThrottler _floodThrottler;
    /** <p>Throttles excessive lookup operations. */
    private LookupThrottler _lookupThrottler;
    /** <p>Ban hammer for abusive lookup peers. */
    private LookupBanHammer _lookupBanner;
    /** <p>Floodfill monitor job for capability management. */
    private final Job _ffMonitor;
    /** <p>Job to probe stale floodfill peers. */
    private final ProbeStalePeerJob _probeStalePeerJob;
    /** <p>Job to refresh RouterInfo on contact. */
    private final ContactDrivenRefreshJob _contactRefreshJob;
    /** <p>Job to prefetch introducer RIs of unreachable peers. */
    private final IntroducerLookupJob _introducerLookupJob;
    /** <p>Batched search timeout entries keyed by bucket. */
    private final ConcurrentHashMap<Long, List<TimeoutEntry>> _searchTimeouts;
    /** <p>Periodic processor for elapsed search timeouts. */
    private final BatchedSearchTimeoutProcessor _timeoutProcessor;
    /**
     * <p>The generation of each entry we have already pushed to each floodfill that
     * was holding an older copy, so a stale peer is told once per generation and not
     * once per delivery. Outer key is the entry, inner key the floodfill, value the
     * publish date we sent it.
     */
    private final ConcurrentHashMap<Hash, ConcurrentHashMap<Hash, Long>> _toldNewerAt;

    /**
     * <p>This is the flood redundancy. Entries are
     * sent to this many other floodfills.
     * Was 7 through release 0.9; 5 for 0.9.1.
     * 4 as of 0.9.2; 3 as of 0.9.9
     * Raised to 10: wider RI/LS propagation improves lookup success
     * and reduces dead-zone risk from date-based routing key rotation.
     * Bandwidth cost is negligible (~2KB per store × 10 FFs).
     */
    public static final int MAX_TO_FLOOD = 10;
    /** <p>Priority for flood outbound messages. */
    private static final int FLOOD_PRIORITY = OutNetMessage.PRIORITY_NETDB_FLOOD;

    /** <p>Cap on {@link #_toldNewerAt}; the map is swept when it is reached. */
    static final int STALE_PUSH_MAX_KEYS = 512;
    /** <p>Peers recorded for one entry before its record is dropped and started over. */
    static final int STALE_PUSH_MAX_PEERS = 16;
    /** <p>A generation older than this is not worth pushing again, in ms. */
    static final long STALE_PUSH_MS = 60 * 60 * 1000L;

    /**
     * <p>Max age (ms) for a RouterInfo stored in our NetDB before we consider
     * refreshing it.  RIs published within this window are treated as fresh.
     */
    static final long MAX_RI_AGE_BEFORE_REFRESH_MS = 60L * 60 * 1000;
    /** <p>Timeout for individual flood messages. */
    private static final int FLOOD_TIMEOUT = 10*1000;
    /** <p>Advance time before midnight to flood to next routing key for RouterInfo. */
    static final long NEXT_RKEY_RI_ADVANCE_TIME = 45*60*1000L;
    /** <p>Advance time before midnight to flood to next routing key for LeaseSet. */
    private static final long NEXT_RKEY_LS_ADVANCE_TIME = 10*60*1000L;
    /** <p>Number of additional peers to flood near routing key rollover. */
    private static final int NEXT_FLOOD_QTY = 2;
    /** <p>Max job queue lag before skipping exploratory searches. */
    private static final int MAX_LAG_BEFORE_SKIP_SEARCH = SystemVersion.isSlow() ? 1000 : 500;
    /** <p>Delay before publishing RouterInfo at startup. */
    private static final int PUBLISH_JOB_DELAY = 15*1000;
    /** <p>Rate-limit Client subDb exploratory drop WARN (10s). @since 0.9.71+. */
    private static volatile long _lastClientSubDbWarn;
    /** <p>Interval between the client subDB warnings. */
    private static final long CLIENT_SUBDB_WARN_INTERVAL = 10*1000L;
    /**
     * <p>Config property for floodfill participation.
     * @since 0.9.66 moved from {@link FloodfillMonitorJob}
     */
    public static final String PROP_FLOODFILL_PARTICIPANT = "router.floodfillParticipant";
    /**
     * <p>Config property recording floodfill status at previous restart.
     * @since 0.9.66
     */
    public static final String PROP_FLOODFILL_AT_RESTART = "router.wasFloodfill";

    /**
     * <p>Main DB.
     * @param context the router context
     */
    public FloodfillNetworkDatabaseFacade(RouterContext context) {
        this(context, FloodfillNetworkDatabaseSegmentor.MAIN_DBID);
    }

    /**
     * <p>Sub DBs.
     *
     * @param context the router context
     * @param dbid null for main DB
     * @since 0.9.61
     */
    public FloodfillNetworkDatabaseFacade(RouterContext context, Hash dbid) {
        super(context, dbid);
        _activeFloodQueries = new ConcurrentHashMap<>();
        _verifiesInProgress = new ConcurrentHashSet<>(8);
        _searchTimeouts = new ConcurrentHashMap<>();
        _timeoutProcessor = new BatchedSearchTimeoutProcessor();
        _toldNewerAt = new ConcurrentHashMap<>(64);

        long[] rate = new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR };
        _context.statManager().createRequiredRateStat("netDb.successTime", "Time for successful NetDb lookup", "NetworkDatabase", rate);
        _context.statManager().createRequiredRateStat("netDb.failedTime", "Time a failed NetDb search takes", "NetworkDatabase", rate);
        _context.statManager().createRequiredRateStat("netDb.lookupsFailedLeaseSet", "Failed Iterative LeaseSet lookups", "NetworkDatabase", rate);
        _context.statManager().createRequiredRateStat("netDb.lookupsFailedRouterInfo", "Failed Iterative RouterInfo lookups", "NetworkDatabase", rate);
        _context.statManager().createRateStat("netDb.lookupsFailedLeaseSetZeroTry", "Failed LeaseSet lookups with zero peers queried", "NetworkDatabase", rate);
        _context.statManager().createRateStat("netDb.lookupsFailedRouterInfoZeroTry", "Failed RouterInfo lookups with zero peers queried", "NetworkDatabase", rate);
        _context.statManager().createRateStat("netDb.failedAttemptedPeers", "Number of peers we sent a search to that failed", "NetworkDatabase", rate);
        _context.statManager().createRateStat("netDb.successPeers", "Number of peers we sent a search to that succeeded", "NetworkDatabase", rate);
        _context.statManager().createRateStat("netDb.failedPeers", "Number of peers failing to respond to a NetDb lookup", "NetworkDatabase", rate);
        _context.statManager().createRequiredRateStat("netDb.searchCount", "Total number of searches sent", "NetworkDatabase", rate);
        _context.statManager().createRequiredRateStat("netDb.failedRetries", "Additional queries for failed Iterative search", "NetworkDatabase", rate);
        _context.statManager().createRequiredRateStat("netDb.successRetries", "Additional queries for successful Iterative search", "NetworkDatabase", rate);
        _context.statManager().createRateStat("netDb.searchMessageCount", "Total number of messages for all searches sent", "NetworkDatabase", rate);
        _context.statManager().createRateStat("netDb.searchSkippedRecentFetch", "LeaseSet searches skipped for a fetch seconds ago", "NetworkDatabase", rate);
        _context.statManager().createRateStat("netDb.staleStorePushed", "Our newer LeaseSet sent to a floodfill holding an older copy", "NetworkDatabase", rate);
        // Removed: netDb.searchReplyValidated (no emission; read by the Tuner, which therefore saw an absent stat). It was never emitted, so it read as an
        // absent stat rather than a zero one, and every graph, Tuner rule and health
        // check that referenced it silently no-oped. Nothing here ever measured.
        // Removed: netDb.searchReplyNotValidated (same). It was never emitted, so it read as an
        // absent stat rather than a zero one, and every graph, Tuner rule and health
        // check that referenced it silently no-oped. Nothing here ever measured.
        _context.statManager().createRateStat("netDb.searchReplyValidationSkipped", "Skipped NetDb search replies (unreliable peers)", "NetworkDatabase", rate);
        _context.statManager().createRequiredRateStat("netDb.republishQuantity", "Number of peers we need to send a found LeaseSet to", "NetworkDatabase", rate);
        // for ISJ
        _context.statManager().createRateStat("netDb.RILookupDirect", "Number of direct Iterative RouterInfo lookups", "NetworkDatabase", rate);
        // late reply grace period cache
        _context.statManager().createRateStat("netDb.lateReplyCacheSize", "Size of late reply grace period cache", "NetworkDatabase", rate);
        _context.statManager().createRateStat("netDb.lateReplyTimedOut", "Timed out peers added to late reply cache", "NetworkDatabase", rate);
        // Removed: netDb.clientSubDbExploratoryDrop (no emission). It was never emitted, so it read as an
        // absent stat rather than a zero one, and every graph, Tuner rule and health
        // check that referenced it silently no-oped. Nothing here ever measured.
        _context.statManager().createRateStat("netDb.clientSubDbExploratoryFallback", "Client subDb expl. fallback to main NetDb", "NetworkDatabase", rate);
        // No need to start the FloodfillMonitorJob for client subDb.
        if (isClientDb()) {_ffMonitor = null; _probeStalePeerJob = null; _contactRefreshJob = null; _introducerLookupJob = null;}
        else {
            _ffMonitor = new FloodfillMonitorJob(_context, this);
            _probeStalePeerJob = new ProbeStalePeerJob(_context, this);
            _contactRefreshJob = new ContactDrivenRefreshJob(_context, this);
            _introducerLookupJob = new IntroducerLookupJob(_context, this);
        }
    }

    /** <p>Start monitor jobs, throttle, and optional router refresh. */
    @Override
    public synchronized void startup() {
        boolean isFF;
        super.startup();
        if (_ffMonitor != null) {_context.jobQueue().addJob(_ffMonitor);}
        if (_probeStalePeerJob != null) {_context.jobQueue().addJob(_probeStalePeerJob);}
        if (_contactRefreshJob != null) {_context.jobQueue().addJob(_contactRefreshJob);}
        // Self-staggered: the job sets its own randomized initial delay.
        if (_introducerLookupJob != null) {_context.jobQueue().addJob(_introducerLookupJob);}
        if (isClientDb()) {isFF = false;}
        else {
            isFF = _context.getBooleanProperty(PROP_FLOODFILL_PARTICIPANT);
            _lookupThrottler = new LookupThrottler(this);
            _lookupBanner = new LookupBanHammer();
            startTimeoutProcessor();
        }

        long down = _context.router().getEstimatedDowntime();
        if (!_context.commSystem().isDummy() && !isClientDb() &&
            (down == 0 || (!isFF && down > 30*60*1000L) || (isFF && down > 24*60*60*1000L))) {
            // refresh old routers
            Job rrj = new RefreshRoutersJob(_context, this);
            rrj.getTiming().setStartAfter(_context.clock().now() + 5*60*1000L);
            _context.jobQueue().addJob(rrj);
        }
    }

    /** <p>Register message handlers for DatabaseLookup and DatabaseStore. */
    @Override
    protected void createHandlers() {
        // Only initialize the handlers for the flooodfill netDb.
        if (!isClientDb()) {
            if (_log.shouldInfo()) {_log.info("[" + this + "] -> Initializing the Floodfill NetDb message handlers");}
            _context.inNetMessagePool().registerHandlerJobBuilder(DatabaseLookupMessage.MESSAGE_TYPE, new FloodfillDatabaseLookupMessageHandler(_context, this));
            _context.inNetMessagePool().registerHandlerJobBuilder(DatabaseStoreMessage.MESSAGE_TYPE, new FloodfillDatabaseStoreMessageHandler(_context, this));
        }
    }

    /**
     * <p>Register a search timeout to be processed in batches.
     * Instead of creating individual IterativeTimeoutJob for each peer,
     * we register here and a single BatchedSearchTimeoutJob processes all at once.
     *
     * @param peer the target key whose search timeout is being registered
     * @param search the search term
     * @param timeoutMs the absolute time when the timeout expires
     */
    public void registerSearchTimeout(Hash peer, IterativeSearchJob search, long timeoutMs) {
        if (peer == null || search == null) { return; }
        long bucket = (timeoutMs / 1000) * 1000;
        TimeoutEntry entry = new TimeoutEntry(peer, search);
        _searchTimeouts.computeIfAbsent(bucket, k -> Collections.synchronizedList(new ArrayList<>())).add(entry);
    }

    /**
     * <p>Process all elapsed search timeouts.
     * Called by BatchedSearchTimeoutJob.
     */
    public void processElapsedTimeouts() {
        long now = _context.clock().now();
        long currentBucket = (now / 1000) * 1000;
        for (Long bucket : _searchTimeouts.keySet()) {
            if (bucket <= currentBucket) {
                List<TimeoutEntry> entries = _searchTimeouts.remove(bucket);
                if (entries != null) {
                    List<TimeoutEntry> toProcess;
                    synchronized (entries) {
                        toProcess = new ArrayList<>(entries);
                    }
                    for (TimeoutEntry entry : toProcess) {
                        entry.search.failed(entry.peer, true);
                    }
                }
            }
        }
    }

    /**
     * <p>Start the batched timeout processor.
     * Called from {@link #startup()}.
     */
    public void startTimeoutProcessor() {
        _timeoutProcessor.schedule(2000);
    }

    /**
     * <p>Lightweight entry for batched timeout processing.
     */
    private static class TimeoutEntry {
        /** <p>The peer being searched for. */
        final Hash peer;
        /** <p>The search job being timed out. */
        final IterativeSearchJob search;

        /**
         * <p>Entry for a peer that failed to respond.
         *
         * @param peer the peer that didn't respond
         * @param search the search job to notify on timeout
         */
        TimeoutEntry(Hash peer, IterativeSearchJob search) {
            this.peer = peer;
            this.search = search;
        }
    }

    /**
     * <p>Batched job that processes all search timeouts periodically.
     * Instead of having thousands of individual IterativeTimeoutJob in the queue,
     * we have a single job that processes all elapsed timeouts.
     * Runs via {@link SimpleTimer2} instead of JobQueue to avoid duplicate execution issues.
     */
    private class BatchedSearchTimeoutProcessor extends SimpleTimer2.TimedEvent {
        /**
         * <p>Schedule the processor with a 2-second initial delay.
         */
        public BatchedSearchTimeoutProcessor() {
            super(SimpleTimer2.getInstance(), 2000);
        }

        /** <p>Process all elapsed search timeouts and reschedule. */
        public void timeReached() {
            processElapsedTimeouts();
            reschedule(2000);
        }

        /**
         * <p>Job name for the job queue display.
         *
         * @return the name of the job
         */
        public String getName() { return "BatchedSearchTimeout"; }
    }

    /**
     * <p>If we are floodfill, turn it off and tell everybody.
     * @since 0.8.9
     */
    @Override
    public synchronized void shutdown() {
        // only if not forced ff or not restarting
        boolean floodfillEnabled;
        synchronized(this) {
            floodfillEnabled = _floodfillEnabled;
        }
        if (floodfillEnabled && !(_context.router().scheduledGracefulExitCode() == Router.EXIT_HARD_RESTART ||
            _context.router().scheduledGracefulExitCode() == Router.EXIT_GRACEFUL_RESTART)) {
            // turn off to build a new RI...
            synchronized(this) {_floodfillEnabled = false;}
            // true -> publish inline
            // but job queue is already shut down, so sendStore() called by rebuildRouterInfo() won't work...
            _context.router().rebuildRouterInfo(true);
            // ...so force a flood here
            RouterInfo local = _context.router().getRouterInfo();
            if (local != null && _context.router().getUptime() > PUBLISH_JOB_DELAY) {
                flood(local);
                // let the messages get out...
                new SimpleTimer2.TimedEvent(_context.simpleTimer2()) {
                    /** <p>Allow time for flood messages to be dispatched. */
                    @Override
                    public void timeReached() {
                        // Messages should have been sent by now
                    }
                }.schedule(5000);
            }
        }
        if (_ffMonitor != null) {_context.jobQueue().removeJob(_ffMonitor);}
        _timeoutProcessor.cancel();
        if (_floodThrottler != null) {_floodThrottler.cancel();}
        if (_lookupThrottler != null) {_lookupThrottler.cancel();}
        if (_lookupBanner != null) {_lookupBanner.cancel();}
        super.shutdown();
    }

    /**
     * <p>This maybe could be shorter than RepublishLeaseSetJob.REPUBLISH_LEASESET_TIMEOUT,
     * because we are sending direct, but unresponsive floodfills may take a while due to timeouts.
     */
    static final long PUBLISH_TIMEOUT = 45*1000L;

    /**
     * <p>Send our RI to the closest floodfill.
     * @throws IllegalArgumentException if the local router info is invalid
     */
    @Override
    public void publish(RouterInfo localRouterInfo) throws IllegalArgumentException {
        if (localRouterInfo == null) throw new IllegalArgumentException("Impossible: null local RouterInfo?");
        // should this be after super? why not publish locally?
        if (_context.router().isHidden()) return; // DE-nied!
        super.publish(localRouterInfo);
        // Wait until we've read in the RI's so we can find the closest floodfill
        if (!isInitialized()) {
            if (_log.shouldInfo()) {_log.info("Attempted to publish our RouterInfo before NetDb initialized, will retry shortly");}
            return;
        }
        // No use sending if we have no addresses, unless maybe we used to have addresses? Not worth it...
        if (localRouterInfo.getAddresses().isEmpty()) {return;}
        if (_context.router().getUptime() > PUBLISH_JOB_DELAY) {
            if (_log.shouldInfo())
                _log.info("Publishing our RouterInfo");
            sendStore(localRouterInfo.getIdentity().calculateHash(), localRouterInfo, null, null, PUBLISH_TIMEOUT, null);
        } else {
            // Transports may rapidly force republishes at startup as they collect addresses and reachability status from UPnP,
            // peers, and peer testing so "debounce" them by delaying slightly
            if (_log.shouldInfo())
                _log.info("Delaying slightly before publishing our RouterInfo");
            DelayedPublish dp = new DelayedPublish(localRouterInfo);
            dp.schedule(3*1000L);
        }
    }

    /**
     * <p>Don't actually publish unless the RI didn't change during the delay.
     * @since 0.9.65
     */
    private class DelayedPublish extends SimpleTimer2.TimedEvent {
        /** <p>Our own router info. */
        private final RouterInfo localRouterInfo;
        /**
         * <p>Publish this RouterInfo once the delay has elapsed.
         *
         * @param local the RouterInfo to publish after delay
         */
        public DelayedPublish(RouterInfo local) {
            super(_context.simpleTimer2());
            localRouterInfo = local;
        }
        /** <p>Publish the RouterInfo if it hasn't changed during the delay. */
        public void timeReached() {
            RouterInfo latest = _context.router().getRouterInfo();
            boolean shouldLog = _log.shouldWarn() || _log.shouldInfo();
            // Clock may skew during startup so we do an exact == check, not <=
            if (latest.getDate() == localRouterInfo.getDate()) {
                if (shouldLog) {
                    _log.warn("Publishing our RouterInfo after delay" + (_log.shouldInfo() ? ": " + localRouterInfo : ""));
                }
                sendStore(localRouterInfo.getIdentity().calculateHash(), localRouterInfo, null, null, PUBLISH_TIMEOUT, null);
            } else {
                // Do nothing, there's another one of these right behind us
                if (shouldLog) {
                    _log.warn("RouterInfo changed, not publishing old one" + (_log.shouldInfo() ? ": " + localRouterInfo : ""));
                }
            }
        }
    }

    /** <p>Initial number of concurrent floodfill peers for store operations. */
    private static final int INITIAL_CONCURRENT = 2;

    /**
     * <p>How many floodfills one of our own LeaseSets is stored on.
     * <p>A store lands on the floodfills nearest our destination key as we
     * currently see them, so a floodfill holding an older copy that has since
     * fallen out of that set never receives the update, and it keeps answering
     * lookups with it for as long as it considers the copy current - which is
     * judged on the LeaseSet's <i>latest</i> lease with a 30 s fudge
     * ({@link LeaseSet#isCurrent(long)}), not the earliest. A set whose first
     * lease died at minute 2 of a 10-minute lease therefore answers dead leases
     * for about eight more minutes, and a peer sent to a dead lease gets no
     * answer at all: 34 of our SYNs reached the far end of one such path with
     * no SYN-ACK coming back.
     * <p>Two copies cannot cover that - the stale copy is by definition on a
     * floodfill outside the pair. Ten widens the band we refresh on every
     * publish to the same width the network's own healing uses: a router that
     * searches for a LeaseSet re-stores what it found to up to
     * {@link SearchJob#getLeaseResendCount()} of the floodfills that answered
     * it, so ten is the depth at which our publishes and everyone else's
     * searches refresh the same population.
     * <p>Scoped to LeaseSets for destinations we host. Most LeaseSet stores are
     * search-driven - 9.1 stores a minute against 3.4 publishes a minute on a
     * live router - and widening those would multiply a load that is not ours
     * to place.
     *
     * @since 0.9.72+
     */
    static final int LEASESET_STORE_FAN_OUT = 10;

    /**
     * <p>How many floodfill peers a store for this entry should target.
     * <p>Package-visible and pure so the placement rule can be exercised
     * without a facade or a running store job.
     *
     * @param entryType the {@link DatabaseEntry} type, or -1 when the entry is
     *                  unknown
     * @param ours true when the key is a destination this router hosts
     * @return the number of floodfill peers to select and store on
     * @since 0.9.72+
     */
    static int storeFanOut(int entryType, boolean ours) {
        return ours && DatabaseEntry.isLeaseSet(entryType)
               ? LEASESET_STORE_FAN_OUT : INITIAL_CONCURRENT;
    }

    /**
     * <p>Whether sendStore should wide-flood the entry via {@link #flood} when this
     * router participates in floodfill.
     * <p>
     * Only our own RouterInfo, which is the entry this router is authoritative
     * for and whose connections are public anyway. A lease set we publish goes
     * to the floodfills through our client tunnels instead, and that is what has
     * to stay: {@link #flood} sends a direct, token-less store naming the entry,
     * so a floodfill that hosted the destination would name itself as that
     * destination's gateway to the floodfills closest to its key.
     *
     * @param floodfillEnabled whether this router is a floodfill participant
     * @param ds the entry being stored, may be null
     * @return true if flood() should be invoked for this entry
     * @since 0.9.71+
     */
    static boolean shouldFloodOnStore(boolean floodfillEnabled, DatabaseEntry ds) {
        return floodfillEnabled && ds != null &&
               ds.getType() == DatabaseEntry.KEY_TYPE_ROUTERINFO;
    }

    /**
     * <p>How many FloodfillStoreJob instances sendStore should schedule
     * alongside (or instead of) a wide flood.
     * <p>
     * Floodfill + RouterInfo: 0 — the wide flood is the whole delivery, and a
     * reply-based job on top of it would store our own identity twice.
     * Otherwise: {@code selectedCount} staggered multi-peer jobs, which is how a
     * lease set is published — through the client tunnels, the replies driving
     * the success and verify accounting.
     *
     * @param floodfillEnabled whether this router is a floodfill participant
     * @param ds the entry being stored, may be null
     * @param selectedCount peers chosen by selectFloodfillParticipants
     * @return number of FloodfillStoreJob instances to schedule; never negative
     * @since 0.9.71+
     */
    static int storeJobCount(boolean floodfillEnabled, DatabaseEntry ds, int selectedCount) {
        if (ds == null || selectedCount <= 0) {return 0;}
        if (floodfillEnabled && ds.getType() == DatabaseEntry.KEY_TYPE_ROUTERINFO) {return 0;}
        return selectedCount;
    }

    /**
     * <p>Send out a store.
     *
     * @param key the DatabaseEntry hash
     * @param onSuccess may be null; called on reply-based store success (not used for wide-flood-only RI path)
     * @param onFailure may be null; called when no floodfill peers are available or reply-based store fails
     * @param sendTimeout timeout in ms for the reply-based FloodfillStoreJob path
     * @param toIgnore may be null, if non-null, all attempted and skipped targets will be added as of 0.9.53;
     *                 passed through to FloodfillStoreJob (unused for wide-flood-only RI path)
     */
    @Override
    void sendStore(Hash key, DatabaseEntry ds, Job onSuccess, Job onFailure, long sendTimeout, Set<Hash> toIgnore) {
        int concurrent = storeFanOut(ds != null ? ds.getType() : -1, isLocalDestination(key));
        Set<Hash> floodfillParticipants = selectFloodfillParticipants(toIgnore, concurrent);
        if (floodfillParticipants == null || floodfillParticipants.isEmpty()) {
            if (onFailure != null) {
                _context.jobQueue().addJob(onFailure);
            }
            return;
        }
        if (shouldFloodOnStore(floodfillEnabled(), ds)) {flood(ds);}
        int jobs = storeJobCount(floodfillEnabled(), ds, floodfillParticipants.size());
        // Sibling store jobs for one key must not all aim at the same floodfill.
        // Each job asks for the floodfill nearest the key's routing key and is
        // done as soon as that one replies, so with separate skip sets both jobs
        // store to the same peer and the entry lands on a single floodfill - on a
        // live router 9.1 LeaseSet stores a minute against 3.4 publishes a minute,
        // about two sends for one copy. StoreState takes the skip set by reference
        // and adds every peer it tries to it, so one shared set pushes each job to
        // the next nearest floodfill: one copy of the entry per job on the network
        // for the same messages, and a searcher that cannot reach the first
        // floodfill still finds another.
        Set<Hash> shared = sharedSkipSet(toIgnore);
        // The floodfills this fan-out aims at, so it reports them in one row
        List<Hash> targets = new ArrayList<>(jobs);
        int idx = 0;
        for (Hash peer : floodfillParticipants) {
            if (idx >= jobs) {break;}
            // Schedule FloodfillStoreJob, passing onSuccess/onFailure as callbacks.
            // The store job fires onSuccess via StoreJob.succeed() only when the
            // store actually completes — NOT immediately. The old code short-
            // circuited with addJob(onSuccess) which skipped the store entirely and
            // was incorrect for LeaseSet publication.
            final int delay = (int) Math.min(idx * 1000L, 10_000);
            new SimpleTimer2.TimedEvent(_context.simpleTimer2()) {
                /** <p>Submit the store job after delay to spread flood load. */
                @Override
                public void timeReached() {
                    _context.jobQueue().addJob(new FloodfillStoreJob(
                        _context, FloodfillNetworkDatabaseFacade.this,
                        key, ds, onSuccess, onFailure, sendTimeout, shared));
                }
            }.schedule(delay);
            targets.add(peer);
            idx++;
        }
        if (_log.shouldInfo() && !targets.isEmpty()) {
            String name;
            if (ds instanceof LeaseSet) {
                String tunnelName = getTunnelName(((LeaseSet) ds).getDestination());
                name = tunnelName != null ? "LeaseSet for '" + tunnelName + "'"
                                          : "LeaseSet for [" + key.toShortBase32() + "]";
            } else {
                name = "RouterInfo for [" + key.toShortBase64() + "]";
            }
            // Nothing failed and nothing was flooded to get here - this runs once
            // per publish, and names every floodfill the publish stores to.
            _log.info(storeFanOutLine(name, storeRouteLabel(ds, key), targets));
        }
    }

    /**
     * <p>How the store for this entry leaves us, in words.
     * <p>Derived from {@link StoreJob#leaseSetStoreRoute}, the same decision the
     * store job makes, so the row cannot claim a path the code did not take. A
     * LeaseSet for a destination we host leaves through that destination's own
     * outbound client tunnels, garlic-wrapped as that client; our own RouterInfo
     * has no tunnel of its own and goes direct or out an exploratory tunnel,
     * decided per send, so for it this returns null.
     *
     * @param ds the entry being stored, null to get null
     * @param key the entry's key, used to tell our own RouterInfo from a leaseSet
     * @return the path in words, or null when the entry has no tunnel of its own
     * @since 0.9.72+
     */
    private String storeRouteLabel(DatabaseEntry ds, Hash key) {
        if (ds == null || !ds.isLeaseSet()) {return null;}
        StoreJob.StoreRoute route = StoreJob.leaseSetStoreRoute(isClientDb(),
                                                                _context.keyRing().get(key) != null,
                                                                ds.getType());
        switch (route) {
            case CLIENT: return "Via its own outbound tunnels";
            case EXPLORATORY: return "Via exploratory tunnels";
            default: return "Garlic-wrapped, via exploratory tunnels";
        }
    }

    /**
     * <p>The one row a store fan-out writes: what is stored, how it leaves, and
     * every floodfill it aims at.
     * <p>One row per fan-out, not one per floodfill: a publish to ten floodfills
     * wrote ten rows that repeated the entry's name nine times and differed only
     * in the peer hash - 20,890 of these rows in 54 minutes on a live router.
     * The hashes are five to a line, which keeps ten of them inside the line
     * limit without splitting a hash.
     *
     * @param name what is stored, e.g. {@code LeaseSet for 'wall.i2p'}
     * @param route how it leaves us, or null when the entry has no tunnel of its
     *              own, in which case the row reports the job count instead
     * @param targets the floodfills stored to, in the order the jobs were queued,
     *                never null and never empty
     * @return the entry, each hash bracketed so the console links it
     * @since 0.9.72+
     */
    static String storeFanOutLine(String name, String route, List<Hash> targets) {
        StringBuilder buf = new StringBuilder(96);
        buf.append("Storing ").append(name).append(" -> ");
        if (route != null) {
            buf.append(route);
        } else {
            buf.append("Queued ").append(targets.size()).append(" store jobs");
        }
        int i = 0;
        for (Hash h : targets) {
            if (i == 0) {buf.append("\n* Floodfills: ");}
            else {buf.append(i % 5 == 0 ? "\n* " : " ");}
            buf.append('[').append(h.toShortBase64()).append(']');
            i++;
        }
        return buf.toString();
    }

    /**
     * <p>The skip set the store jobs for one entry share. A caller that passes its
     * own set keeps it - every peer attempted is added to it, as documented on
     * {@link #sendStore} - and a caller that passes none gets a set shared by
     * every job this call starts, which is what stops the jobs from all storing
     * to the same floodfill.
     * <p>The set is handed to {@link StoreState} by reference and mutated from
     * several job threads, so it must tolerate concurrent access.
     *
     * @param toIgnore the caller's set, or null
     * @return the set to pass to each store job, never null
     * @since 0.9.72+
     */
    static Set<Hash> sharedSkipSet(Set<Hash> toIgnore) {
        return toIgnore != null ? toIgnore
                                : Collections.newSetFromMap(new ConcurrentHashMap<Hash, Boolean>());
    }

    /**
     * <p>Selects a set of floodfill participant peers to which data should be sent:
     * random selection among the filtered floodfill participants, preferring peers
     * not queried in the last 60s to spread load, with a fallback top-up so store
     * operations never starve.
     *
     * @param toIgnore the set of peer hashes to exclude from selection, may be null
     * @param concurrent the maximum number of peers to select
     * @return a set of floodfill participant Hashes; never null but possibly empty if no suitable peers found
     */
    private Set<Hash> selectFloodfillParticipants(Set<Hash> toIgnore, int concurrent) {
        List<Hash> participants = ((FloodfillPeerSelector) getPeerSelector()).selectFloodfillParticipants(toIgnore, getKBuckets());
        if (participants.isEmpty()) {
            return Collections.emptySet();
        }
        Collections.shuffle(participants, _context.random());
        Set<Hash> recentlyQueried = new HashSet<>(Math.min(concurrent, participants.size()));
        for (Hash h : participants) {
            if (isRecentlyQueried(h)) {recentlyQueried.add(h);}
        }
        return selectStoreParticipants(participants, concurrent, recentlyQueried);
    }

    /**
     * <p>Select up to {@code concurrent} store participants, preferring peers not
     * queried in the last 60s to spread load, with a fallback top-up so store
     * operations never starve.
     *
     * @param shuffled the shuffled candidate peers (may be empty)
     * @param concurrent the maximum number of peers to select
     * @param recentlyQueried hashes of peers queried within the cooldown period
     * @return the selected peers; never null, possibly empty
     */
    static Set<Hash> selectStoreParticipants(List<Hash> shuffled, int concurrent, Set<Hash> recentlyQueried) {
        Set<Hash> rv = new HashSet<>(concurrent);
        for (Hash h : shuffled) {
            if (rv.size() >= concurrent) {break;}
            if (!recentlyQueried.contains(h)) {
                rv.add(h);
            }
        }
        // Top up with recently-queried peers if we fell short, so stores never starve
        if (rv.size() < concurrent) {
            for (Hash h : shuffled) {
                if (rv.size() >= concurrent) {break;}
                if (!rv.contains(h)) {
                    rv.add(h);
                }
            }
        }
        return rv;
    }

    /**
     * <p>Increments and tests.
     *
     * @param key the key being flooded, tested against the per-key flood allowance
     * @return true if the flood should be throttled for this key
     * @since 0.7.11
     */
    boolean shouldThrottleFlood(Hash key) {
        FloodThrottler ft;
        synchronized(this) {
            ft = _floodThrottler;
        }
        return ft != null && ft.shouldThrottle(key);
    }

    /**
     * <p>Takes one of the in-flight flood slots, so the number of floods running at
     * once stays bounded however many distinct keys arrive. A caller that gets true
     * must hand the slot back with {@link #releaseFloodSlot()} when its flood is
     * done.
     *
     * @return true if a slot was taken, false if every slot is busy or this router
     *         is not floodfilling, in which case nothing was taken
     * @since 0.9.72+
     */
    boolean tryFloodSlot() {
        FloodThrottler ft;
        synchronized(this) {
            ft = _floodThrottler;
        }
        return ft != null && ft.tryFloodSlot();
    }

    /**
     * <p>Hands back one in-flight flood slot taken by {@link #tryFloodSlot()}.
     *
     * @since 0.9.72+
     */
    void releaseFloodSlot() {
        FloodThrottler ft;
        synchronized(this) {
            ft = _floodThrottler;
        }
        if (ft != null) {
            ft.releaseFloodSlot();
        }
    }

    /**
     * <p>Check if lookup from a peer should be banned.
     *
     * @param from the peer hash
     * @param id the tunnel ID
     * @return true if the lookup should be banned
     * @since 0.9.59
     */
    boolean shouldBanLookup(Hash from, TunnelId id) {
        // null before startup
        return _lookupBanner == null || _lookupBanner.shouldBan(from, id);
    }

    /**
     * <p>Increments and tests.
     *
     * @param from the peer hash that sent the lookup
     * @param id the tunnel ID the lookup arrived on
     * @return true if the lookup should be throttled for this peer/tunnel
     * @since 0.7.11
     */
    boolean shouldThrottleLookup(Hash from, TunnelId id) {
        // null before startup
        return _lookupThrottler == null || _lookupThrottler.shouldThrottle(from, id);
    }

    /**
     * <p>The lookup throttler, or null before startup. Its getters report the caps
     * a lookup was actually measured against, so a log line can name those
     * numbers instead of a hand-written copy of them.
     *
     * @return the throttler, or null before startup
     * @since 0.9.72+
     */
    LookupThrottler lookupThrottler() { return _lookupThrottler; }

    /**
     * <p>If we are floodfill AND the key is not throttled,
     * flood it, otherwise don't.
     *
     * @param ds the entry to flood, which must be a LeaseSet for the store to accept it
     * @return if we did
     * @since 0.9.36 for NTCP2
     */
    public boolean floodConditional(DatabaseEntry ds) {
        if (!floodfillEnabled()) {return false;}
        Hash h = ds.getHash();
        if (_context.banlist().isBanlistedForever(h) || _context.banlist().isBanlistedHostile(h)) {
            return false;
        }
        if (shouldThrottleFlood(h)) {
            _context.statManager().addRateData("netDb.floodThrottled", 1);
            return false;
        }
        flood(ds);
        return true;
    }

    /**
     * <p>Send to a subset of all floodfill peers, skipping none.
     *
     * @param ds the entry to store and flood to the closest floodfill participants
     * @return the floodfill peers the entry was actually sent to, 0 if there was
     *         nobody to flood to or every candidate was refused
     * @since 0.9.36 for NTCP2
     */
    public int flood(DatabaseEntry ds) {
        return flood(ds, null);
    }

    /**
     * <p>Send to a subset of all floodfill peers, skipping one of them.
     * <p>We do this to implement Kademlia within the floodfills, i.e. we flood to
     * those closest to the key.
     *
     * @param ds the entry to store and flood to the closest floodfill participants
     * @param exclude a peer to skip - the one that just handed us the entry, which
     *                demonstrably holds it - or null to skip none
     * @return the floodfill peers the entry was actually sent to, 0 if there was
     *         nobody to flood to or every candidate was refused
     * @since 0.9.72+
     */
    public int flood(DatabaseEntry ds, Hash exclude) {
        Hash key = ds.getHash();
        RouterKeyGenerator gen = _context.routerKeyGenerator();
        Hash rkey = gen.getRoutingKey(key);
        FloodfillPeerSelector sel = (FloodfillPeerSelector)getPeerSelector();
        final int type = ds.getType();
        final boolean isls = ds.isLeaseSet();
        final boolean isls2 = isls && type != DatabaseEntry.KEY_TYPE_LEASESET;
        final SigType lsSigType = (isls && type != DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) ?
                                  ds.getKeysAndCert().getSigningPublicKey().getType() :
                                  null;
        // One tag for every row this pass writes, in the entry's own form: a RouterInfo key
        // written in the lease-set form links to an entry that does not exist. See entryTag().
        final String tag = entryTag(key, ds);
        int max = MAX_TO_FLOOD;
        // increase candidates because we will be skipping some
        if (type == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) {max *= 4;}
        else if (isls2) {max *= 3;}
        List<Hash> peers = sel.selectFloodfillParticipants(rkey, max, getKBuckets());
        if (peers.isEmpty()) {
            // The sender is acked either way, so this is the only place the gap
            // is visible: with no candidate the entry stops here and never
            // spreads, which is the floodfill failing at its one job.
            _context.statManager().addRateData("netDb.floodNoPeers", 1);
            if (_log.shouldWarn()) {
                _log.warn("Flooding the entry for [" + tag + "] -> No floodfill candidates");
            }
            return 0;
        }

        // todo key cert skip?
        long until = gen.getTimeTillMidnight();
        if ((type != DatabaseEntry.KEY_TYPE_ROUTERINFO && until < NEXT_RKEY_LS_ADVANCE_TIME &&
             (((LeaseSet)ds).getLatestLeaseDate() - _context.clock().now()) > until) ||
            (type == DatabaseEntry.KEY_TYPE_ROUTERINFO && until < NEXT_RKEY_RI_ADVANCE_TIME)) {
            // to avoid lookup failures after midnight, also flood to some closest to the
            // next routing key for a period of time before midnight.
            Hash nkey = gen.getNextRoutingKey(key);
            List<Hash> nextPeers = sel.selectFloodfillParticipants(nkey, NEXT_FLOOD_QTY, getKBuckets());
            int i = 0;
            for (Hash h : nextPeers) {
                // Don't flood an RI back to itself
                // Not necessary, a ff will do its own flooding (reply token == 0)
                // But other implementations may not...
                if (h.equals(key)) {continue;}
                // todo key cert skip?
                if (!peers.contains(h)) {
                    peers.add(h);
                    i++;
                }
                if (i >= MAX_TO_FLOOD) {break;}
            }
            if (i > 0 && _log.shouldDebug()) {
                _log.debug("Flooding the entry for [" + tag + "] to " + i + " more, just before midnight");
            }
        }
        int flooded = 0;
        for (int i = 0; i < peers.size(); i++) {
            Hash peer = peers.get(i);
            // The peer that handed us this entry holds it already, so sending it back
            // is an echo, not a spread. Every store edge is echoed across today: the
            // closest-to-key set is the same set for every floodfill, and the echo
            // comes back as a refused duplicate - 103,034 refusals in an 11.5 minute
            // ring on 2026-12-16, 83,435 of them for one destination.
            if (!floodsTo(peer, exclude)) {continue;}
            // Unvalidated: shouldFloodTo() reads only the peer's own immutable
            // RouterInfo fields (version, signing key type, encryption key type)
            // plus the banlist, all of which the validating lookup would answer
            // from the very same stored entry. Validating here would run the
            // whole validate() ban cascade — up to MAX_TO_FLOOD times per store.
            RouterInfo target = lookupRIUnvalidated(peer);
            if (!shouldFloodTo(key, type, lsSigType, peer, target)) {
                if (_log.shouldDebug()) {
                    _log.debug("Not flooding [" + tag + "] to [" + peer.toShortBase64() + "] -> Too old");
                }
                continue;
            }
            DatabaseStoreMessage msg = new DatabaseStoreMessage(_context);
            msg.setEntry(ds);
            OutNetMessage m = new OutNetMessage(_context, msg, _context.clock().now() + FLOOD_TIMEOUT, FLOOD_PRIORITY, target);
            Job floodFail = new FloodFailedJob(_context, peer);
            m.setOnFailedSendJob(floodFail);
            // we want to give credit on success, even if we aren't sure,
            // because otherwise no use noting failure
            Job floodGood = new FloodSuccessJob(_context, peer);
            m.setOnSendJob(floodGood);
            _context.commSystem().processMessage(m);
            flooded++;
            if (_log.shouldDebug()) {
                // Collapsed per entry and peer: 8,550 rows in 53 minutes, one per floodfill
                // we hand the same entry to, up to twenty per entry.
                _log.debugThrottled("flood-send " + tag + ' ' + peer.toShortBase64(),
                                    "Flooding the entry for [" + tag + "] -> Sending to [" +
                                    peer.toShortBase64() + "]");
            }
            if (flooded >= MAX_TO_FLOOD) {break;}
        }

        if (_log.shouldDebug()) {
            _log.debug("Flooded the entry for [" + tag + "] to " + flooded + " of " + peers.size() + " peers");
        }
        return flooded;
    }

    /**
     * <p>Tell a floodfill about a LeaseSet we hold that is newer than the copy it just
     * pushed at us.
     * <p>A floodfill holding a stale copy answers every later search with it, and the
     * store path repairs nothing: the refusal path acks the sender and drops the entry,
     * so the peer stays behind until the destination happens to publish again. This is
     * the one case worth answering - the equal-dated copies that make up the other 340
     * of every 341 refusals are echoes, and {@link #floodsTo} already stops us throwing
     * those back over the edge they arrived on.
     * <p>"Newer" is the publish date, which is not the same as more useful, so the send
     * is checked against the leases as well: ours must still have a live lease, and both
     * copies must carry an expiry with ours the later of the two. A later generation
     * with a shorter lease window would be accepted by the peer's own anti-clobber rule
     * and then expire first, taking the destination out from under both of us.
     * <p>Bounded four ways: once per (entry, peer, generation) through
     * {@link #_toldNewerAt}, only to a floodfill we would store to anyway, only while
     * our own copy has a live lease, and only when our lease outlasts theirs.
     *
     * <p>Lease sets only. A router publishes its own RouterInfo on its own schedule, so
     * a floodfill holding an older one is corrected at that router's next publish, and a
     * stale RouterInfo is usually still reachable - while a stale LeaseSet points at
     * dead tunnels and nothing but a publish or this push replaces it. See the
     * RouterInfo branch of {@link HandleFloodfillDatabaseStoreMessageJob}.
     *
     * @param key the key the entry is held under
     * @param held the copy we hold, strictly newer than what the peer sent
     * @param incoming the copy the peer sent, older than ours
     * @param peer the floodfill that sent the older copy
     * @since 0.9.72+
     */
    void pushNewerLeaseSet(Hash key, LeaseSet held, LeaseSet incoming, Hash peer) {
        if (!floodfillEnabled() || isClientDb() || key == null || held == null || peer == null) {return;}
        long heldDate = KademliaNetworkDatabaseFacade.comparedDate(held);
        // Nothing to repair with: a copy with no live lease is no better a guide than
        // the one the peer holds, and a date of zero is an entry that carries none.
        if (heldDate <= 0 || !held.isCurrent(Router.LEASE_FUDGE_FACTOR)) {return;}
        long heldExpiry = KademliaNetworkDatabaseFacade.expiryDate(held);
        long incomingExpiry = KademliaNetworkDatabaseFacade.expiryDate(incoming);
        // A peer whose copy carries no expiry is not worth answering either: we cannot
        // show our copy reaches further, and an entry with no expiry is not a stale
        // generation we are repairing.
        if (!pushExtendsReachability(heldExpiry, incomingExpiry)) {return;}
        long now = _context.clock().now();
        ConcurrentHashMap<Hash, Long> told = _toldNewerAt.get(key);
        if (!pushIsDue(told == null ? null : told.get(peer), heldDate)) {return;}
        if (_toldNewerAt.size() >= STALE_PUSH_MAX_KEYS) {
            long cutoff = now - STALE_PUSH_MS;
            _toldNewerAt.entrySet().removeIf(e -> newestGeneration(e.getValue()) < cutoff);
            if (_toldNewerAt.size() >= STALE_PUSH_MAX_KEYS) {return;}
        }
        RouterInfo target = lookupRIUnvalidated(peer);
        if (target == null || _context.banlist().isBanlisted(peer)) {return;}
        String caps = target.getCapabilities();
        if (caps == null || caps.indexOf(CAPABILITY_FLOODFILL) < 0 || !StoreJob.shouldStoreTo(target)) {return;}
        told = _toldNewerAt.computeIfAbsent(key, k -> new ConcurrentHashMap<>(4));
        // Past the cap the record is started over rather than grown: the cost of losing
        // it is one extra send to one peer, not a leak.
        if (told.size() >= STALE_PUSH_MAX_PEERS) {told.clear();}
        told.put(peer, Long.valueOf(heldDate));
        DatabaseStoreMessage msg = new DatabaseStoreMessage(_context);
        msg.setEntry(held);
        OutNetMessage m = new OutNetMessage(_context, msg, now + FLOOD_TIMEOUT, FLOOD_PRIORITY, target);
        _context.commSystem().processMessage(m);
        _context.statManager().addRateData("netDb.staleStorePushed", 1);
        if (_log.shouldDebug()) {
            _log.debug("Pushing our newer LeaseSet for [" + KademliaNetworkDatabaseFacade.liveShortBase32(key) +
                       "] to [" + peer.toShortBase64() + "] -> It holds an older copy" +
                       "\n* Ours expires: " + KademliaNetworkDatabaseFacade.leaseDate(heldExpiry, now) +
                       " * Theirs expires: " + KademliaNetworkDatabaseFacade.leaseDate(incomingExpiry, now));
        }
    }

    /**
     * <p>Pure decision: does our copy keep the destination reachable longer than the
     * copy the peer is holding?
     * <p>The generation check the caller has already made compares publish dates, and a
     * later publication is not automatically a longer lease - a destination can
     * republish with a shorter window. Sending that copy is worse than sending nothing:
     * the peer's anti-clobber rule accepts the later date, it replaces the longer-lived
     * entry, and the destination goes unreachable on both of us sooner. An entry with no
     * expiry at all is refused on both sides for the same reason - nothing can be shown
     * about how far it reaches.
     *
     * @param heldExpiry when our copy's last lease ends, 0 if it carries no expiry
     * @param incomingExpiry when the peer's copy ends, 0 if it carries no expiry
     * @return true to send ours
     * @since 0.9.72+
     */
    static boolean pushExtendsReachability(long heldExpiry, long incomingExpiry) {
        // An expiry of zero means the entry carries none, so it proves nothing about
        // reachability - not ours, and not theirs if they sent a malformed entry.
        return heldExpiry > 0 && incomingExpiry > 0 && heldExpiry > incomingExpiry;
    }

    /**
     * <p>Pure decision: does this floodfill still need telling about the entry?
     * <p>True the first time we find it behind, and again when our copy moves to a new
     * generation - the date recorded is the generation we told it about, so a newer
     * copy reopens the send and a repeat of the same one does not. That is what keeps a
     * peer pushing one stale copy 300 times a second from being answered 300 times.
     *
     * @param toldAt the publish date we last pushed to this peer for this entry, or
     *               null if we never have
     * @param heldDate the publish date of the copy we hold now
     * @return true to send our copy
     * @since 0.9.72+
     */
    static boolean pushIsDue(Long toldAt, long heldDate) {
        return toldAt == null || toldAt.longValue() != heldDate;
    }

    /**
     * <p>The newest generation recorded for one entry, across every peer we told it to.
     *
     * @param peers the peer-to-generation record for one entry, non-null
     * @return the newest publish date recorded, or 0 if the record is empty
     */
    private static long newestGeneration(ConcurrentHashMap<Hash, Long> peers) {
        long rv = 0;
        for (Long l : peers.values()) {
            if (l.longValue() > rv) {rv = l.longValue();}
        }
        return rv;
    }

    /**
     * <p>Whether a floodfill candidate is a target for the entry at all, before any
     * check of the peer's own RouterInfo.
     * <p>The peer that just handed us the entry is not a target: it holds that copy,
     * and the send back is an echo that returns as a refused duplicate. The
     * closest-to-key candidate set is the same set for every floodfill, so without
     * this the entry is pushed back over the very edge it arrived on.
     *
     * @param peer the candidate's hash, non-null
     * @param exclude the peer to skip, typically the sender, or null to skip none
     * @return true to consider this candidate
     * @since 0.9.72+
     */
    static boolean floodsTo(Hash peer, Hash exclude) {
        return exclude == null || !peer.equals(exclude);
    }

    /**
     * <p>Determines if we should flood the database store to a peer.
     *
     * @param key the database entry hash
     * @param type database store type
     * @param lsSigType may be null
     * @param peer the target peer hash
     * @param target the peer's RouterInfo, may be null
     * @return true if the store should be flooded to this peer
     * @since 0.9.39
     */
    private boolean shouldFloodTo(Hash key, int type, SigType lsSigType, Hash peer, RouterInfo target) {
        if ((target == null) || (_context.banlist().isBanlisted(peer))) {return false;}
        // Don't flood an RI back to itself
        // Not necessary, a ff will do its own flooding (reply token == 0)
        // But other implementations may not...
        if (type == DatabaseEntry.KEY_TYPE_ROUTERINFO && peer.equals(key)) {return false;}
        if (peer.equals(_context.routerHash())) {return false;}
        if ((type == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2 || lsSigType == SigType.RedDSA_SHA512_Ed25519) &&
            !StoreJob.shouldStoreEncLS2To(target)) {
            return false;
        }
        return StoreJob.shouldStoreTo(target);
    }

    /** <p>Record the store failure in the peer profile. */
    private static class FloodFailedJob extends JobImpl {
        /** <p>The peer whose reply is awaited. */
        private final Hash _peer;

        /**
         * <p>Record a failed store for the given peer.
         *
         * @param ctx router context whose profile manager records the failure
         * @param peer the floodfill peer whose flood failed, whose profile is penalized
         */
        public FloodFailedJob(RouterContext ctx, Hash peer) {
            super(ctx);
            _peer = peer;
        }

        public String getName() {return "Flood failed";}
        /** <p>Record the store failure in the peer profile. */
        public void runJob() {getContext().profileManager().dbStoreFailed(_peer);}
    }

    /**
     * <p>Note in the profile that the store succeeded.
     * @since 0.9.19
     */
    private static class FloodSuccessJob extends JobImpl {
        /** <p>The peer being processed. */
        private final Hash _peer;

        /**
         * <p>Record a successful store for the given peer.
         *
         * @param ctx router context whose profile manager records the success
         * @param peer the floodfill peer
         */
        public FloodSuccessJob(RouterContext ctx, Hash peer) {
            super(ctx);
            _peer = peer;
        }

        public String getName() {return "Flood succeeded";}
        /** <p>Record the store success in the peer profile. */
        public void runJob() {getContext().profileManager().dbStoreSuccessful(_peer);}
    }

    /**
     * <p>Public, called from console. This wakes up the floodfill monitor,
     * which will rebuild the RI and log in the event log,
     * and call setFloodfillEnabledFromMonitor which really sets it.
     * @param yes true to become floodfill, false to stop
     */
    public synchronized void setFloodfillEnabled(boolean yes) {
        if ((yes != _floodfillEnabled) && (_ffMonitor != null)) {
            _context.jobQueue().removeJob(_ffMonitor);
            _ffMonitor.getTiming().setStartAfter(_context.clock().now() + 1000);
            _context.jobQueue().addJob(_ffMonitor);
        }
    }

    /**
     * <p>
     * Package private, called from FloodfillMonitorJob. This does not wake up the floodfill monitor.
     * @param yes true to become floodfill, false to stop; true also creates the throttler and HFDSMJ stats
     * @since 0.9.34
     */
    synchronized void setFloodfillEnabledFromMonitor(boolean yes) {
        _floodfillEnabled = yes;
        if (yes && _floodThrottler == null) {
            _floodThrottler = new FloodThrottler();
            _context.statManager().createRateStat("netDb.floodThrottled", "How often we decline to flood the NetDb", "NetworkDatabase", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
            _context.statManager().createRateStat("netDb.floodNoPeers", "How often we had no floodfill peer to flood to", "NetworkDatabase", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
            // following are for HFDSMJ
            _context.statManager().createRequiredRateStat("netDb.storeFloodNew", "Time to flood out a newly received NetDb entry", "NetworkDatabase", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
            _context.statManager().createRateStat("netDb.storeFloodOld", "How often we receive a stale NetDb entry", "NetworkDatabase", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        }
    }

    /**
     * <p>Whether this router is currently acting as a floodfill.
     *
     * @return true if enabled, as set from the config or the floodfill monitor
     */
    @Override
    public boolean floodfillEnabled() {
        return _floodfillEnabled;
    }

    /**
     * <p>Checks if a RouterInfo has floodfill capability.
     *
     * @param peer may be null, returns false if null
     * @return true if the RouterInfo advertises the 'f' floodfill capability
     */
    public static boolean isFloodfill(RouterInfo peer) {
        if (peer == null) {return false;}
        String caps = peer.getCapabilities();
        return caps.indexOf(CAPABILITY_FLOODFILL) >= 0;
    }

    /**
     * <p>Return all RouterInfo entries from the local data store.
     *
     * @return list of known RouterInfo objects, never null
     */
    public List<RouterInfo> getKnownRouterData() {
        List<RouterInfo> rv = new ArrayList<>();
        DataStore ds = getDataStore();
        if (ds != null) {
            for (DatabaseEntry o : ds.getEntries()) {
                if (o.getType() == DatabaseEntry.KEY_TYPE_ROUTERINFO) {rv.add((RouterInfo)o);}
            }
        }
        return rv;
    }

    /**
     * <p>Lookup using exploratory tunnels.
     * <p>
     * Caller should check negative cache and/or banlist before calling.
     * <p>
     * Begin a kademlia style search for the key specified, which can take up to timeoutMs and
     * will fire the appropriate jobs on success, on timeout, or if the kademlia
     * search completes without any match.
     *
     * @return always null; the caller is notified through onFindJob or onFailedLookupJob
     */
    @Override
    SearchJob search(Hash key, Job onFindJob, Job onFailedLookupJob, long timeoutMs, boolean isLease) {
        return search(key, onFindJob, onFailedLookupJob, timeoutMs, isLease, null);
    }

    /**
     * <p>Lookup using the client's tunnels.
     * <p>
     * Caller should check negative cache and/or banlist before calling.
     * Every path either schedules a search or queues onFailedLookupJob —
     * never returns without notifying the caller.
     *
     * @param fromLocalDest use these tunnels for the lookup, or null for exploratory
     * @return null always
     * @since 0.9.10
     */
    SearchJob search(Hash key, Job onFindJob, Job onFailedLookupJob, long timeoutMs, boolean isLease, Hash fromLocalDest) { // NOSONAR S3516 returns null by design, callers use callbacks
        // Client sub-DBs cannot use exploratory tunnels (reply routing needs the
        // client's session); those searches are delegated to the main NetDb.
        if (key == null) {
            if (_log.shouldWarn()) {_log.warn("NULL key search requested -> Failing callbacks");}
            failSearchCallbacks(onFindJob, onFailedLookupJob);
            return null;
        } else if (isLease && redundantLeaseSetSearch(key)) {
            // A fetch inside the window already answered for this key, and what it
            // brought back cannot carry a message, so a second fanout returns the
            // same entry at the cost of another round of queries. Measured live on
            // one client's own destination: 243 searches in 85 minutes, 217 of them
            // successful, 3,587 queries sent, because the copy each one stored held
            // no live lease and the next send therefore read the key as missing.
            // Only an entry with no live lease is held off this way - a LeaseSet that
            // is current but expiring is refreshed on schedule, as before.
            _context.statManager().addRateData("netDb.searchSkippedRecentFetch", 1);
            if (_log.shouldDebug()) {
                _log.debugThrottled("ls-refetch " + key.toShortBase32(),
                                    "LeaseSet for [" + liveShortBase32(key) +
                                    "] fetched moments ago holds no live lease -> Searching again next window");
            }
            if (onFailedLookupJob != null) {_context.jobQueue().addJob(onFailedLookupJob);}
            return null;
        } else if (fromLocalDest == null && isClientDb()) {
            // Client sub-Db + no client tunnels: exploratory search cannot run
            // here. Delegate to the main NetDb so the lookup still completes
            // and callbacks fire, instead of dropping the job silently.
            FloodfillNetworkDatabaseFacade main = getMainFacade();
            if (main != null && main != this) {
                _context.statManager().addRateData("netDb.clientSubDbExploratoryFallback", 1);
                long now = _context.clock().now();
                long last = _lastClientSubDbWarn;
                if (now - last > CLIENT_SUBDB_WARN_INTERVAL && _log.shouldDebug()) {
                    _lastClientSubDbWarn = now;
                    _log.debug("Delegating client sub-NetDb search to main NetDb -> No local destination");
                }
                return main.search(key, onFindJob, onFailedLookupJob, timeoutMs, isLease, null);
            }
            // Main facade unavailable (startup/shutdown race): fail closed.
            if (_log.shouldWarn()) {_log.warn("Main NetDb unavailable for delegated search -> Failing search callbacks");}
            failSearchCallbacks(onFindJob, onFailedLookupJob);
            return null;
        } else if (fromLocalDest != null) {
            // Client-initiated search always starts immediately, even if a
            // floodfill-triggered search for the same key is already in
            // progress.  This prevents our own lookups from being deferred
            // behind a floodfill-relayed search that may fail or time out.
            // We skip the _activeFloodQueries dedup so our search runs
            // independently; complete() is a safe no-op if the key is not
            // in the map or if it removes the floodfill search's entry.
            if (_log.shouldDebug()) {
                // Throttled per netdb, not per key: 208,284 rows in a 264-minute ring
                // over 7,233 distinct keys, so a per-key throttle collapsed 1.2x and
                // spent a suppressor slot on every key - the map is capped at 4,096, so
                // it was also evicting its own bookkeeping. One key per netdb bounds the
                // family at a row a minute and puts the volume in the count. The search
                // itself reports what it did and how it ended.
                _log.debugThrottled("client-search " + this,
                                    "Client search for [" + key.toShortBase32() + "] -> " + this);
            }
            IterativeSearchJob job = new IterativeSearchJob(_context, this, key, onFindJob, onFailedLookupJob,
                                                            (int)timeoutMs, isLease, fromLocalDest);
            _context.jobQueue().addJob(job);
            return null;
        } else {
            boolean isNew = false;
            FloodSearchJob searchJob = _activeFloodQueries.get(key);
            if (searchJob == null) {
                searchJob = new IterativeSearchJob(_context, this, key, onFindJob, onFailedLookupJob, (int)timeoutMs,
                                                   isLease, fromLocalDest);
                FloodSearchJob existing = _activeFloodQueries.putIfAbsent(key, searchJob);
                if (existing != null) {
                    searchJob = existing;
                } else {
                    isNew = true;
                }
            }

            if (isNew) {
                if (_log.shouldDebug()) {
                    // Collapsed per key: 9,127 rows in 53 minutes, one per search started
                    // from an exploratory lookup, and the same key is searched again the
                    // moment a reply times out.
                    _log.debugThrottled("kad-search " + key.toShortBase32(),
                                        "New search via exploratory tunnels for [" + key.toShortBase32() +
                                        "] -> " + this);
                }
                _context.jobQueue().addJob(searchJob);
            } else {
                if (_log.shouldDebug()) {
                    _log.debug("Deferred Search for [" + key.toShortBase32() + "] with " +
                               _activeFloodQueries.size() + " in progress");
                }
                searchJob.addDeferred(onFindJob, onFailedLookupJob, timeoutMs, isLease);
                // not necessarily LS
                _context.statManager().addRateData("netDb.lookupDeferred", 1, searchJob.getExpiration()-_context.clock().now());
            }
            return null;
        }
    }

    /**
     * <p>Main (router) NetDb facade, or null if not yet available.
     * Client sub-DBs delegate exploratory searches here so callbacks always fire.
     *
     * @return the main FloodfillNetworkDatabaseFacade, or null
     * @since 0.9.71+
     */
    private FloodfillNetworkDatabaseFacade getMainFacade() {
        NetworkDatabaseFacade ndb = _context.netDb();
        if (ndb instanceof FloodfillNetworkDatabaseFacade) {return (FloodfillNetworkDatabaseFacade) ndb;}
        return null;
    }

    /**
     * <p>Queue failure callbacks so a search that cannot start never leaves
     * the caller waiting for a timeout that will never be scheduled.
     * Success and failure jobs may both be non-null (lookupDestination);
     * on failure both roles collapse to the finished/failed job.
     *
     * @param onFindJob may be null
     * @param onFailedLookupJob may be null
     * @since 0.9.71+
     */
    private void failSearchCallbacks(Job onFindJob, Job onFailedLookupJob) {
        Job fail = onFailedLookupJob != null ? onFailedLookupJob : onFindJob;
        if (fail != null) {_context.jobQueue().addJob(fail);}
    }

    /**
     * <p>Must be called by the search job queued by search() on success or failure.
     * @param key the key whose pending search is being retired
     */
    void complete(Hash key) {
        _activeFloodQueries.remove(key);
    }

    /**
     * <p>Notify that we heard from or about a peer, e.g. we received a
     * DatabaseStoreMessage from them.  The ContactDrivenRefreshJob will
     * consider refreshing their RouterInfo if it is stale.
     *
     * @param peer the peer hash we heard from or about
     * @since 0.9.70+
     */
    public void contactHeardFrom(Hash peer) {
        if (_contactRefreshJob != null) {
            _contactRefreshJob.heardFrom(peer);
        }
    }

    /**
     * <p>Fire a DirectLookupJob for a stale peer, deduplicated via _activeFloodQueries.
     * Caller should already have verified the peer is stale and not recently probed.
     *
     * @param peer the stale peer's router hash, which keys the deduplication map
     * @param ri the peer's RouterInfo, used by the job to verify the entry
     * @since 0.9.70
     */
    void probeStalePeer(Hash peer, RouterInfo ri) {
        FloodSearchJob searchJob = _activeFloodQueries.get(peer);
        if (searchJob == null) {
            searchJob = new DirectLookupJob(_context, this, peer, ri, null, null);
            FloodSearchJob existing = _activeFloodQueries.putIfAbsent(peer, searchJob);
            if (existing != null) return;
            if (_log.shouldDebug()) {
                // The age is the finding: "stale" alone never said how stale, and the
                // row named no action either. Collapsed per peer - 2,852 rows in 64
                // minutes at DEBUG, the same handful of peers the refresh sweep keeps
                // coming back to.
                _log.debugThrottled("probe-stale " + peer.toShortBase64(),
                                    "Probing a stale peer [" + peer.toShortBase64() +
                                    "] -> RouterInfo published " +
                                    DataHelper.formatDuration(_context.clock().now() - ri.getPublished()) +
                                    " ago");
            }
            _context.jobQueue().addJob(searchJob);
        }
    }

    /**
     * <p>List of the hashes of currently known floodfill peers.
     *
     * @return list of floodfill peer hashes, not including our own hash;
     *         not sorted and not shuffled
     */
    public List<Hash> getFloodfillPeers() {
        FloodfillPeerSelector sel = (FloodfillPeerSelector)getPeerSelector();
        return sel.selectFloodfillParticipants(getKBuckets());
    }

    /**
     * <p>Checks if verification is in progress for the specified hash.
     *
     * @param h the key whose verifying floodfill is being tested
     * @return true if a FloodfillVerifyStoreJob for this key is still running
     * @since 0.7.10
     */
    boolean isVerifyInProgress(Hash h) {return _verifiesInProgress.contains(h);}

    /**
     * <p>Marks verification as started for the specified hash.
     *
     * @param h the key being verified by a FloodfillVerifyStoreJob
     * @since 0.7.10
     */
    void verifyStarted(Hash h) {_verifiesInProgress.add(h);}

    /**
     * <p>Marks verification as finished for the specified hash.
     *
     * @param h the key whose verifying floodfill has just completed
     * @since 0.7.10
     */
    void verifyFinished(Hash h) {_verifiesInProgress.remove(h);}

    /**
     * <p>Minimum number of active peers before dropping router info lookups.
     * NTCP connections drop quickly but SSU takes a while, so this is
     * kept a little higher than 1 or 2.
     */
    protected static final int MIN_ACTIVE_PEERS = SystemVersion.isSlow() ? 16 : 32;

    /**
     * <p>Search for a newer router info, drop it from the db if the search fails,
     * unless just started up or have bigger problems.
     */
    @Override
    protected void lookupBeforeDropping(Hash peer, RouterInfo info) {
        // Skip lookup for banned routers - no point looking up before dropping
        if (_context.banlist().isBanlisted(peer)) {
            dropAfterLookupFailed(peer, DROP_BANLISTED);
            return;
        }

        if (_context.commSystem().isEstablished(peer)) {
            // see DirectLookupJob
            boolean isNew = false;
            Job onFindJob = new DropLookupFoundJob(_context, peer, info);
            Job onFailedLookupJob = new DropLookupFailedJob(_context, peer, info);
            FloodSearchJob searchJob = _activeFloodQueries.get(peer);
            if (searchJob == null) {
                searchJob = new DirectLookupJob(_context, this, peer, info, onFindJob, onFailedLookupJob);
                FloodSearchJob existing = _activeFloodQueries.putIfAbsent(peer, searchJob);
                if (existing != null) {
                    searchJob = existing;
                } else {
                    isNew = true;
                }
            }
            if (isNew) {
                if (_log.shouldDebug()) {
                    _log.debug("Direct RouterInfo lookup for [" + peer.toShortBase64() + "]");
                }
                _context.jobQueue().addJob(searchJob);
            } else {
                if (_log.shouldDebug()) {
                    _log.debug("Pending Direct RouterInfo lookup for [" + peer.toShortBase64() + "]");
                }
                searchJob.addDeferred(onFindJob, onFailedLookupJob, 10*1000L, false);
            }
            return;
        }

        // following are some special situations, we don't want to drop the peer in these cases
        long uptime = _context.router().getUptime();
        String nofail = _context.getProperty("router.noFailGracePeriod");
        if (nofail != null) {
            try {FloodfillNetworkDatabaseFacade.DONT_FAIL_PERIOD = Long.parseLong(nofail)*60*1000L;}
            catch (NumberFormatException nfe) { /* unparseable override; keep the default no-fail grace period */ }
        }
        int knownRouters = getKBucketSetSize();
        if (info.getNetworkId() == _networkID && (knownRouters < MIN_REMAINING_ROUTERS || (uptime < DONT_FAIL_PERIOD && knownRouters < 2000) ||
            _context.commSystem().countActivePeers() <= MIN_ACTIVE_PEERS) || _context.commSystem().getStatus() == Status.DISCONNECTED) {
            if (_log.shouldInfo()) {
                // Throttled per peer and reason: 162 rows in 28 minutes, the same
                // handful of floodfills failing a lookup every search while the
                // grace period holds us off dropping them. The reason does not
                // change, so one row a minute per reason per peer says it all.
                boolean grace = uptime < DONT_FAIL_PERIOD && knownRouters < 2000;
                _log.infoThrottled("floodfill-nodrop-" + peer.toShortBase64() +
                                   '-' + (grace ? "grace" : "router-issues"),
                                   "Lookup of [" + peer.toShortBase64() + "] failed -> Not dropping the peer" +
                                   (grace ? " (startup grace period)" : " (our router has issues)"));
            }
            return;
        }

        // should we skip the search?
        boolean forceExplore = _context.getBooleanProperty("router.exploreWhenFloodfill");
        Hash us = _context.routerHash();
        boolean isUs = us.equals(info.getIdentity().getHash());
        String MIN_VERSION = "0.9.64";
        String v = info.getVersion();
        boolean isHidden = _context.router().isHidden();
        boolean fast = !isUs && (info.getCapabilities().indexOf(Router.CAPABILITY_BW256) >= 0 ||
                       info.getCapabilities().indexOf(Router.CAPABILITY_BW512) >= 0 ||
                       info.getCapabilities().indexOf(Router.CAPABILITY_BW_UNLIMITED) >= 0);
        boolean uninteresting = !isHidden && (VersionComparator.comp(v, MIN_VERSION) < 0 && !fast) &&
                                _context.netDb().getKnownRouters() > 2000 && !isUs;
        String caps = info.getCapabilities();
        boolean floodfillEnabled;
        synchronized(this) {
            floodfillEnabled = _floodfillEnabled;
        }
        if ((floodfillEnabled && !forceExplore) ||
             _context.router().gracefulShutdownInProgress() ||
             _context.jobQueue().getMaxLag() > MAX_LAG_BEFORE_SKIP_SEARCH ||
             _context.banlist().isBanlisted(peer) || uninteresting) {
            /**
             * <p>
             * Don't try to overload ourselves (e.g. failing 3000 router refs at once, and then firing off 3000 netDb lookup tasks)
             * Also don't queue a search if we have plenty of routerinfos, as
             * KBucketSetSize() includes leasesets but avoids locking.
             */
            if (_log.shouldDebug()) {
                boolean ffEnabled;
                synchronized(this) {
                    ffEnabled = _floodfillEnabled;
                }
                if (ffEnabled && !forceExplore) {
                    _log.debug("Skipping lookup of RouterInfo [" + peer.toShortBase64() + "] -> Floodfill mode active");
                } else if (_context.banlist().isBanlistedForever(peer)) {
                    _log.debug("Skipping lookup of RouterInfo [" + peer.toShortBase64() + "] -> Banlisted");
                } else if (uninteresting) {
                    _log.debug("Skipping lookup of RouterInfo [" + peer.toShortBase64() + "] -> Uninteresting");
                } else if (_context.jobQueue().getMaxLag() > MAX_LAG_BEFORE_SKIP_SEARCH) {
                    _log.debug("Skipping lookup of RouterInfo [" + peer.toShortBase64() + "] -> High Job Lag");
                }
                super.lookupBeforeDropping(peer, info);
                return;
            }
        }

        // The following doesn't kick in most of the time, because of
        // the 2000-router threshold in the "uninteresting" test above,
        // that value is pretty small compared to typical netdb sizes.

        // Skip lookup for low tier routers - we ban them anyway
        boolean isLowTier = caps.indexOf(Router.CAPABILITY_BW12) >= 0 ||
                          caps.indexOf(Router.CAPABILITY_BW32) >= 0 ||
                          caps.indexOf(Router.CAPABILITY_BW64) >= 0;
        boolean isUnreachable = caps.indexOf(Router.CAPABILITY_UNREACHABLE) >= 0;
        if (isLowTier && isUnreachable) {
            dropAfterLookupFailed(peer, DROP_UNREACHABLE);
            return;
        }

        if (caps.indexOf(CAPABILITY_FLOODFILL) >= 0) {
            PeerProfile prof = _context.profileOrganizer().getProfile(peer);
            if (prof == null) {
                super.lookupBeforeDropping(peer, info);
                return;
            }
            // classification similar to that in FloodfillPeerSelector
            long now = _context.clock().now();
            long installed = _context.getProperty("router.firstInstalled", 0L);
            boolean enforceHeard = installed > 0 && (now - installed) > 2*60*60*1000L;
            if (enforceHeard && prof.getFirstHeardAbout() > now - 3*60*60*1000L) {
                super.lookupBeforeDropping(peer, info);
                return;
            }
            DBHistory hist = prof.getDBHistory();
            if (hist == null) {
                super.lookupBeforeDropping(peer, info);
                return;
            }
            long cutoff = now - 30*60*1000L;
            long lastLookupSuccess = hist.getLastLookupSuccessful();
            long lastStoreSuccess = hist.getLastStoreSuccessful();
            if (uptime > 30*60*1000L && lastLookupSuccess < cutoff && lastStoreSuccess < cutoff) {
                super.lookupBeforeDropping(peer, info);
                return;
            }
            cutoff = now - 2*60*60*1000L;
            long lastLookupFailed = hist.getLastLookupFailed();
            long lastStoreFailed = hist.getLastStoreFailed();
            if (lastLookupFailed > cutoff || lastStoreFailed > cutoff ||
                lastLookupFailed > lastLookupSuccess || lastStoreFailed > lastStoreSuccess) {
                super.lookupBeforeDropping(peer, info);
                return;
            }
            double maxFailRate = 0.95;
            if (_context.router().getUptime() > 60*60*1000L) {
                RateStat rs = _context.statManager().getRate("peer.failedLookupRate");
                if (rs != null) {
                    Rate r = rs.getRate(RateConstants.ONE_HOUR);
                    if (r != null) {
                        double currentFailRate = r.getAverageValue();
                        maxFailRate = Math.min(0.95d, Math.max(0.20d, 1.25d * currentFailRate));
                    }
                }
            }
            double failRate = hist.getFailedLookupRate().getRate(RateConstants.ONE_HOUR).getAverageValue();
            if (failRate >= 1 || failRate > maxFailRate) {
                return;
            }
        }

        if (_log.shouldDebug()) {
            _log.debug("Initiating Floodfill Lookup of [" + peer.toShortBase64() + "] before dropping" +
                       "\n* Published: " + DataHelper.formatTime(info.getPublished()));
        }
        search(peer, new DropLookupFoundJob(_context, peer, info), new DropLookupFailedJob(_context, peer, info), 8*1000L, false);
    }

    /** <p>Remove a failing peer after a lookup timeout. */
    private class DropLookupFailedJob extends JobImpl {
        /** <p>The peer being searched for. */
        private final Hash _peer;

        /**
         * <p>Job to drop the peer after a lookup timeout.
         *
         * @param ctx router context the job runs against
         * @param peer the floodfill peer that timed out responding to a lookup
         * @param _info accepted for symmetry with the found job, then dropped
         */
        public DropLookupFailedJob(RouterContext ctx, Hash peer, RouterInfo _info) {
            super(ctx);
            _peer = peer;
        }

        public String getName() { return "Timeout NetDb Lookup for Failing Peer"; }
        /** <p>Remove the peer from the database after lookup failure. */
        public void runJob() {
            // A banned peer is dropped the same way as any other - the ban list
            // is what keeps it out, not this call.
            dropAfterLookupFailed(_peer, DROP_LOOKUP_FAILED);
        }
    }

    /** <p>Verify a failing peer after a successful lookup. */
    private class DropLookupFoundJob extends JobImpl {
        /** <p>The peer the reply goes to. */
        private final Hash _peer;
        /** <p>The router info being stored. */
        private final RouterInfo _info;

        /**
         * <p>Job to verify a failing peer after a successful lookup.
         *
         * @param ctx router context the job runs against
         * @param peer the floodfill peer that returned the same RouterInfo we already had
         * @param info the stored RouterInfo for comparison
         */
        public DropLookupFoundJob(RouterContext ctx, Hash peer, RouterInfo info) {
            super(ctx);
            _peer = peer;
            _info = info;
        }

        public String getName() { return "Verify NetDb Lookup for Failing Peer"; }
        /** <p>Compare updated RouterInfo and drop peer if unchanged. */
        public void runJob() {
            // Skip verification for banned peers
            if (_context.banlist().isBanlisted(_peer)) {
                dropAfterLookupFailed(_peer, DROP_BANLISTED);
                return;
            }
            RouterInfo updated = lookupRouterInfoLocally(_peer);
            if (updated == null || updated.getPublished() <= _info.getPublished()) {
                // they just sent us what we already had
                dropAfterLookupFailed(_peer, DROP_LOOKUP_FAILED);
            }
        }
    }

    /**
     * <p>Look up the tunnel pool nickname for a destination.
     * @param d the destination whose inbound, else outbound, pool nickname is wanted
     * @return the configured nickname, or the empty string if neither pool has one
     */
    public String getTunnelName(Destination d) {
        TunnelPoolSettings in = _context.tunnelManager().getInboundSettings(d.calculateHash());
        String name = (in != null ? in.getDestinationNickname() : null);
        if (name == null) {
            TunnelPoolSettings out = _context.tunnelManager().getOutboundSettings(d.calculateHash());
            name = (out != null ? out.getDestinationNickname() : null);
        }
        if (name == null) {return "";}
        return name;
    }

}

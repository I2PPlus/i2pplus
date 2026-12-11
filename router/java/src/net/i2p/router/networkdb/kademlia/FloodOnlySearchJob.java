package net.i2p.router.networkdb.kademlia;

import java.util.HashSet;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.router.Job;
import net.i2p.router.MessageSelector;
import net.i2p.router.OutNetMessage;
import net.i2p.router.ReplyJob;
import net.i2p.router.RouterContext;

/**
 * <p>Flood-only search implementation for network database lookups.
 * <p>
 * Sends search queries to floodfill peers with no fallback to Kademlia search.
 * Fails completely if no successful match is received from initial peers.
 * Includes enhancements to help routers bootstrap back into the network after losing
 * floodfill references by following floodfill keys in DatabaseSearchReplyMessages.
 *
 * @since 0.8.9
 */
abstract class FloodOnlySearchJob extends FloodSearchJob {
    /** <p>Whether a search reply should be processed. */
    private boolean _shouldProcessDSRM;
    /** <p>Peers that did not answer this search. */
    private final HashSet<Hash> _unheardFrom;

    /** <p>This is a marker to register with the MessageRegistry, it is never sent. */
    private OutNetMessage _out;
    /** <p>Reply message selector. */
    protected final MessageSelector _replySelector;
    /** <p>Job to run on reply. */
    protected final ReplyJob _onReply;
    /** <p>Job to run on timeout. */
    protected final Job _onTimeout;

    /**
     * <p>Flood-only search for the given key against the floodfill network database.
     *
     * @param ctx the router context
     * @param facade the floodfill network database facade
     * @param key the hash key to search for
     * @param onFind job to run on successful find
     * @param onFailed job to run on failure
     * @param timeoutMs the timeout in milliseconds
     * @param isLease true if searching for a lease set
     */
    public FloodOnlySearchJob(RouterContext ctx, FloodfillNetworkDatabaseFacade facade, Hash key, Job onFind, Job onFailed, int timeoutMs, boolean isLease) {
        super(ctx, facade, key, onFind, onFailed, timeoutMs, isLease);
        // these override the settings in super
        _timeoutMs = Math.min(timeoutMs, SearchJob.PER_FLOODFILL_PEER_TIMEOUT);
        _expiration = _timeoutMs + ctx.clock().now();
        _unheardFrom = new HashSet<>(CONCURRENT_SEARCHES);
        _replySelector = new FloodOnlyLookupSelector(ctx, this);
        _onReply = new FloodOnlyLookupMatchJob(ctx, this);
        _onTimeout = new FloodOnlyLookupTimeoutJob(ctx, this);
    }

    /**
     * <p>For DirectLookupJob extension, RI only, different match job.
     *
     * @param ctx the router context
     * @param facade the floodfill network database facade
     * @param key the hash key to search for
     * @param onFind job to run on successful find
     * @param onFailed job to run on failure
     * @param timeoutMs the timeout in milliseconds
     * @since 0.9.56
     */
    protected FloodOnlySearchJob(RouterContext ctx, FloodfillNetworkDatabaseFacade facade, Hash key, Job onFind, Job onFailed, int timeoutMs) {
        super(ctx, facade, key, onFind, onFailed, timeoutMs, false);
        _timeoutMs = timeoutMs;
        _expiration = _timeoutMs + ctx.clock().now();
        _unheardFrom = new HashSet<>(1);
        _replySelector = new FloodOnlyLookupSelector(ctx, this);
        _onReply = new DirectLookupMatchJob(ctx, this);
        _onTimeout = new FloodOnlyLookupTimeoutJob(ctx, this);
    }

    /**
     * <p>Whether a DSRM reply should be processed.
     *
     * @return true if DSRM should be processed
     */
    public boolean shouldProcessDSRM() { return _shouldProcessDSRM; }

    @Override
    public void runJob() {
        throw new UnsupportedOperationException("use override");
    }

    @Override
    public String getName() { return "Start NetDb Search for Floodfill"; }

    /**
     * <p>Note that we heard from the peer.
     *
     * @param peer the peer hash
     * @return number remaining after decrementing
     */
    int decrementRemaining(Hash peer) {
        synchronized(_unheardFrom) {
            _unheardFrom.remove(peer);
            return decrementRemaining();
        }
    }

    @Override
    void failed() {
        synchronized (this) {
            if (_dead) return;
            _dead = true;
        }
        getContext().messageRegistry().unregisterPending(_out);
        long time = System.currentTimeMillis() - _created;
        if (_log.shouldDebug()) {
            long timeLeft = _expiration - getContext().clock().now();
            int unheard;
            synchronized(_unheardFrom) {
                unheard = _unheardFrom.size();
            }
            _log.debug(searchFailedLine(keyTag(), unheard, time, timeLeft, _onFailed.size()));
        }
        synchronized(_unheardFrom) {
            for (Hash h : _unheardFrom)
                getContext().profileManager().dbLookupFailed(h);
        }
        _facade.complete(_key);
        getContext().statManager().addRateData("netDb.failedTime", time);
        for (Job j : _onFailed) {
            getContext().jobQueue().addJob(j);
        }
        _onFailed.clear();
    }

    /**
     * <p>The detail behind a failed flood search: who did not answer, how long the
     * search ran, and how much of its deadline was left when it gave up. The
     * outcome itself is written at info by {@link FloodOnlyLookupMatchJob} or
     * {@link FloodOnlyLookupTimeoutJob}, so this is below it.
     *
     * @param keyTag the search's key tag, from {@link #keyTag()}
     * @param unheardPeers peers asked that never answered, and now blamed for it
     * @param elapsedMs how long the search ran, in ms
     * @param timeLeftMs the deadline still open when it failed, in ms, negative if
     *                   the deadline had already passed
     * @param failureJobs callbacks queued to run because the lookup failed
     * @return the line to log, on two lines, never null
     * @since 0.9.72+
     */
    static String searchFailedLine(String keyTag, int unheardPeers, long elapsedMs, long timeLeftMs,
                                   int failureJobs) {
        return "Floodfill search for " + keyTag + " failed -> Blaming the peers that did not answer" +
               "\n* Peers not answering: " + unheardPeers +
               " * Elapsed: " + DataHelper.formatDuration(elapsedMs) +
               " * " + (timeLeftMs >= 0 ? "Time left: " + DataHelper.formatDuration(timeLeftMs) :
                                         "Deadline passed by: " + DataHelper.formatDuration(-timeLeftMs)) +
               " * Failure jobs: " + failureJobs;
    }

    @Override
    void success() {
        synchronized (this) {
            if (_dead) return;
            _dead = true;
            super.success();
        }
        if (_log.shouldDebug())
            _log.debug(searchSucceededLine(keyTag(), System.currentTimeMillis() - _created, _onFind.size()));
        /**
         * <p>Sadly, we don't know which of the two replied, unless the first one sent a DSRM
         * before the second one sent the answer, which isn't that likely.
         * Would be really nice to fix this, but it isn't clear how unless CONCURRENT_SEARCHES == 1.
         * Maybe don't unregister the msg from the Registry for a while and see if we get a 2nd reply?
         * Or delay the 2nd search for a few seconds?
         * We'll have to rely primarily on other searches (ExploreJob which calls SearchJob,
         * and FloodfillVerifyStoreJob) to record successful searches for now.
         * StoreJob also calls dbStoreSent() which updates the lastHeardFrom timer - this also helps.
         */
        long time = System.currentTimeMillis() - _created;
        synchronized(_unheardFrom) {
            if (_unheardFrom.size() == 1) {
                Hash peer = _unheardFrom.iterator().next();
                getContext().profileManager().dbLookupSuccessful(peer, time);
            }
        }
        _facade.complete(_key);
        getContext().statManager().addRateData("netDb.successTime", time);
        for (Job j : _onFind) {
            getContext().jobQueue().addJob(j);
        }
        _onFind.clear();
    }

    /**
     * <p>The detail behind a successful flood search: how long it ran and how many
     * callbacks it releases. The outcome itself is written at info by
     * {@link FloodOnlyLookupMatchJob}, so this sits below it.
     *
     * @param keyTag the search's key tag, from {@link #keyTag()}
     * @param elapsedMs how long the search ran, in ms
     * @param findJobs callbacks queued to run because the lookup succeeded
     * @return the line to log, on two lines, never null
     * @since 0.9.72+
     */
    static String searchSucceededLine(String keyTag, long elapsedMs, int findJobs) {
        return "Floodfill search for " + keyTag + " succeeded -> Running the find jobs" +
               "\n* Elapsed: " + DataHelper.formatDuration(elapsedMs) + " * Find jobs: " + findJobs;
    }
}

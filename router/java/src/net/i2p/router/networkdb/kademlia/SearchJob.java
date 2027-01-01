package net.i2p.router.networkdb.kademlia;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.DatabaseSearchReplyMessage;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.Job;
import net.i2p.router.JobImpl;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.router.message.SendMessageDirectJob;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;

/**
 * <p>Base class for iterative network database search operations.
 * <p>
 * Searches for a specific key by querying peers iteratively until either the value
 * is found or all available peers are exhausted. Manages search state, timeout handling,
 * and peer selection with configurable concurrency levels.
 * <p>
 * Note that this is rarely used directly and primarily serves as a base for ExploreJob.
 * FloodOnlySearchJob and FloodSearchJob do not extend this class.
 * Does not update peer profile statistics.
 *
 * @since 0.9.71+
 */
public class SearchJob extends JobImpl {
    /** <p>Class logger. */
    protected final Log _log;
    /** <p>Network database facade for peer lookups and storage. */
    protected final KademliaNetworkDatabaseFacade _facade;
    /** <p>Search state. */
    private final SearchState _state;
    /** <p>Success job. */
    private final Job _onSuccess;
    /** <p>Failure job. */
    private final Job _onFailure;
    /** <p>Expiration time. */
    private final long _expiration;
    /** <p>Timeout in ms. */
    private final long _timeoutMs;
    /** <p>Keep stats flag. */
    private final boolean _keepStats;
    /** <p>Is lease flag. */
    private final boolean _isLease;
    /** <p>Pending requeue job. */
    private Job _pendingRequeueJob;
    /** <p>Peer selector. */
    private final PeerSelector _peerSelector;
    /** <p>Deferred searches list. */
    private final List<Search> _deferredSearches;
    /** <p>Deferred cleared flag. */
    private boolean _deferredCleared;
    /** <p>Start time. */
    private long _startedOn;
    /** <p>FF peers exhausted flag. */
    private boolean _floodfillPeersExhausted;
    /** <p>Outstanding FF searches. */
    private int _floodfillSearchesOutstanding;
    /** <p>Message ID bloom XOR. */
    private final long _msgIDBloomXor;
    /** <p>Max concurrent non-lease iterative searches. */
    private static int SEARCH_BREDTH = 3;
    /** <p>Max concurrent lease search queries. */
    private static int SEARCH_BREDTH_LEASE = 8;
    /** <p>Only send the 10 closest "don't tell me about" refs. */
    static final int MAX_CLOSEST = 10;

    /**
     * <p>How long will we give each peer to reply to our search?
     *
     */
    private static final int PER_PEER_TIMEOUT = 8*1000;

    /**
     * <p>Give ourselves 30 seconds to send out the value found to the closest
     * peers /after/ we get a successful match.  If this fails, no biggie, but
     * this'll help heal the network so subsequent searches will find the data.
     * Tunable via the Tuner ({@code netdb.resendTimeout}).
     * @since 0.9.71+
     */
    private static volatile long RESEND_TIMEOUT = 30*1000L;

    /**
     * <p>The current lease republish message window.
     * @return the window in ms
     * @since 0.9.71+
     */
    public static long getResendTimeout() { return RESEND_TIMEOUT; }

    /**
     * <p>Lease republish message window. Tuner may call this.
     * @param val ms, clamped to [10s, 30s]
     * @since 0.9.71+
     */
    public static void setResendTimeout(int val) {
        RESEND_TIMEOUT = Math.max(10*1000, Math.min(30*1000, val));
    }

    /**
     * <p>When we're just waiting for something to change, requeue the search status test
     * every second.
     *
     */
    private static final long REQUEUE_DELAY = 1000;

    /**
     * <p>Create a new search for the routingKey specified.
     *
     * @param context router context supplying the clock, log and job queue
     * @param facade network database the search reads peers and entries from
     * @param key hash being searched for; a null hash, or one with no data,
     * is rejected
     * @param onSuccess job queued once the value is found, may be null
     * @param onFailure job queued once the search is abandoned, may be null
     * @param timeoutMs milliseconds before the search gives up; the expiration
     * is computed as now plus this
     * @param keepStats true to record this search's outcome and duration in the
     * success/failure rate stats
     * @param isLease true when the target is a LeaseSet, selecting the wider
     * breadth, tunnel-routed queries and LeaseSet storage on
     * success; false for exploratory searches
     * @param msgIDBloomXor value XOR'ed with the message ID of each outgoing
     * message, so it does not match the peer's bloom filter
     * @throws IllegalArgumentException if the key is null or has no data
     */
    public SearchJob(RouterContext context, KademliaNetworkDatabaseFacade facade, Hash key,
                     Job onSuccess, Job onFailure, long timeoutMs, boolean keepStats, boolean isLease, long msgIDBloomXor) {
        super(context);
        if ((key == null) || (key.getData() == null)) {throw new IllegalArgumentException("Search for null key?");}
        _log = getContext().logManager().getLog(getClass());
        _facade = facade;
        _state = new SearchState(getContext(), key);
        _onSuccess = onSuccess;
        _onFailure = onFailure;
        _timeoutMs = timeoutMs;
        _keepStats = keepStats;
        _isLease = isLease;
        _deferredSearches = new ArrayList<>(0);
        _peerSelector = facade.getPeerSelector();
        _startedOn = -1;
        _expiration = getContext().clock().now() + timeoutMs;
        _msgIDBloomXor = msgIDBloomXor;
        getContext().statManager().addRateData("netDb.searchCount", 1);
    }

    /** <p>Execute the next step of the iterative search. */
    public void runJob() {
        if (_startedOn <= 0) {_startedOn = getContext().clock().now();}
        if (_log.shouldDebug()) {
            _log.debug("Searching for [" + _state.getTarget().toShortBase64() + "]");
        }
        searchNext();
    }

    /**
     * <p>Get the per-search record of which peers have been tried.
     *
     * @return the state with the attempted, pending and failed peers, never null
     */
    protected SearchState getState() {return _state;}
    /**
     * <p>Get the netdb that started this search.
     *
     * @return the facade, used for local lookups, storing results and peer selection
     */
    protected KademliaNetworkDatabaseFacade getFacade() {return _facade;}
    /**
     * <p>When this search gives up if no peer has answered.
     *
     * @return absolute adjusted time in ms, the creation time plus the timeout
     */
    public long getExpiration() {return _expiration;}
    /**
     * <p>How long the search is allowed to run before it is abandoned.
     *
     * @return the duration in ms given to the constructor
     */
    public long getTimeoutMs() {return _timeoutMs;}

    /** <p>Whether to query only floodfill peers by default. */
    private static final boolean DEFAULT_FLOODFILL_ONLY = true;

    /**
     * <p>
     * This is now misnamed, as it is only used to determine whether to return floodfill peers only.
     *
     * @param ctx router context whose properties decide the floodfill restriction
     * @return false whenever floodfill is enabled or the explore-when-floodfill
     * property is not "true", otherwise the {@code netDb.floodfillOnly} property
     */
    static boolean onlyQueryFloodfillPeers(RouterContext ctx) {
        String forceExplore = ctx.getProperty("router.exploreWhenFloodfill");
        // If we are floodfill, we want the FloodfillPeerSelector (in add()) to include
        // non-ff peers (if required) in DatabaseSearchReplyMessage responses
        // so that Exploration works.
        // ExploreJob is disabled if we are floodfill.
        // The other two places this was called (one below and one in FNDF)
        // have been commented out.
        // Returning false essentially enables kademlia as a backup to floodfill for search responses.

        if (ctx.netDb().floodfillEnabled() || !"true".equals(forceExplore)) {return false;}
        return ctx.getProperty("netDb.floodfillOnly", DEFAULT_FLOODFILL_ONLY);
    }
    /** <p>Timeout per floodfill peer in ms. */
    static final int PER_FLOODFILL_PEER_TIMEOUT = 8*1000;
    /** <p>Minimum timeout in ms. */
    static final long MIN_TIMEOUT = 2*1000L;

    /**
     * <p>Per-peer timeout adjusted for floodfill and remaining time.
     *
     * @param peer router hash whose peer timeout is being looked up, used only
     *             once floodfill peers are exhausted
     * @return the peer's own timeout in ms, or the fixed floodfill timeout while
     *         floodfill queries remain, shortened so it never runs past the
     *         search deadline but never below 2s
     */
    protected int getPerPeerTimeoutMs(Hash peer) {
        int timeout = 0;
        if (_floodfillPeersExhausted && _floodfillSearchesOutstanding <= 0) {timeout = _facade.getPeerTimeout(peer);}
        else {timeout = PER_FLOODFILL_PEER_TIMEOUT;}
        long now = getContext().clock().now();

        if (now + timeout > _expiration) {return (int) Math.max(_expiration - now, MIN_TIMEOUT);}
        else {return timeout;}
    }

    /**
     * <p>Let each peer take up to the average successful search RTT.
     *
     * @return the per peer timeout ms
     */
    protected int getPerPeerTimeoutMs() {
        if (_floodfillPeersExhausted && _floodfillSearchesOutstanding <= 0) {return PER_PEER_TIMEOUT;}
        else {return PER_FLOODFILL_PEER_TIMEOUT;}
    }

    /** <p>Hard limit on total peers to query before giving up. */
    private static final int MAX_PEERS_QUERIED = 64;

    /**
     * <p>Send the next search, or stop if its completed.
     */
    protected void searchNext() {
        if (_state.completed()) {
            if (_log.shouldDebug()) {_log.debug("Exploratory Search already completed");}
            return;
        }
        if (_state.isAborted()) {
            if (_log.shouldInfo()) {_log.info("Exploratory Search aborted");}
            _state.complete();
            fail();
            return;
        }
        if (_log.shouldInfo()) {_log.info("" + _state);}
        if (isLocal()) {
            if (_log.shouldInfo()) {_log.info("Key found locally");}
            _state.complete();
            succeed();
        } else if (isExpired()) {
            if (_log.shouldDebug()) {_log.debug("Search for [" + _state.getTarget().toShortBase64() + "] expired");}
            _state.complete();
            fail();
        } else if (_state.getAttemptedSize() > MAX_PEERS_QUERIED) {
            if (_log.shouldInfo()) {_log.info("Too many peers queried (more than " + MAX_PEERS_QUERIED + ")");}
            _state.complete();
            fail();
        } else {continueSearch();}
    }

    /**
     * <p>True if the data is already locally stored.
     *
     * @return true if the target is already in the local data store
     */
    private boolean isLocal() {return _facade.getDataStore().isKnown(_state.getTarget());}

    /**
     * <p>Whether the search deadline has passed.
     *
     * @return true if the search deadline has passed
     */
    private boolean isExpired() {return getContext().clock().now() >= _expiration;}

    /**
     * <p>Max # of concurrent searches.
     *
     * @return how many peers may be queried at once: 1 while overloaded (job
     * queue lag above 500ms, message delay above 800ms or CPU load
     * above 80), else the greater of half the cores and 8 for a LeaseSet
     * search, or a third of the cores and 3 otherwise
     */
    protected int getBredth() {
        boolean isOverloaded = getContext().jobQueue().getMaxLag() > 500 ||
                               getContext().throttle().getMessageDelay() > 800 ||
                               SystemVersion.getCPULoadAvg() > 80;
        int cores = SystemVersion.getCores();
        if (isOverloaded) {return 1;}
        else if (_isLease) {return Math.max(SEARCH_BREDTH_LEASE, cores / 2);}
        else {return Math.max(SEARCH_BREDTH, cores / 3);}
    }

    /**
     * <p>Send a series of searches to the next available peers as selected by
     * the routing table, but making sure no more than SEARCH_BREDTH are outstanding
     * at any time.
     *
     */
    protected void continueSearch() {
        if (_state.completed()) {
            if (_log.shouldDebug()) {_log.debug("Search already completed -> Nothing to continue");}
            return;
        }
        int toCheck = getBredth() - _state.getPendingSize();
        if (toCheck <= 0) {
            // too many already pending
            if (_log.shouldInfo()) {
                _log.info("Too many queries pending -> Throttling"
                          + " * Pending queries: " + _state.getPendingSize() + " of " + getBredth());
            }
            requeuePending();
            return;
        }
        int sent = 0;
        Set<Hash> attempted = _state.getAttempted();
        while (sent <= 0) {
            boolean onlyFloodfill = true;
            if (_floodfillPeersExhausted && onlyFloodfill && _state.getPending().isEmpty()) {
                if (_log.shouldWarn()) {
                    _log.warn("No non-Floodfill peers left and no search queries pending -> Failing the search"
                              + "\n* Queried: " + _state.getAttemptedSize()
                              + " * Failed: " + _state.getFailedSize());
                }
                fail();
                return;
            }
            List<Hash> closestHashes = getClosestRouters(_state.getTarget(), toCheck, attempted);
            if ((closestHashes == null) || (closestHashes.isEmpty())) {
                if (_state.getPending().isEmpty()) {
                    // we tried to find some peers, but there weren't any and no one else is going to answer
                    if (_log.shouldInfo()) {
                        _log.info("No peers left, and no search queries pending -> Already queried: " +
                                  _state.getAttemptedSize() + " (Failed: " + _state.getFailedSize() + ")");
                    }
                    fail();
                } else {
                    // no more to try, but we might get data or close peers from some outstanding requests
                    if (_log.shouldInfo()) {
                        _log.info("No peers left, but search queries are pending -> Requeueing"
                                  + "\n* Pending searches: " + _state.getPendingSize()
                                  + " * Queried peers: " + _state.getAttemptedSize()
                                  + " * Failed peers: " + _state.getFailedSize());
                    }
                    requeuePending();
                }
                return;
            } else {
                attempted.addAll(closestHashes);
                for (Hash peer : closestHashes) {
                    DatabaseEntry ds = _facade.getDataStore().get(peer);
                    if (ds == null) {
                        if (_log.shouldInfo()) {
                            _log.info("Next closest peer [" + peer.toShortBase64() +
                                      "] was only recently referred to us, sending a search for them");
                        }
                        getContext().netDb().lookupRouterInfo(peer, null, null, _timeoutMs);
                    } else if (!(ds.getType() == DatabaseEntry.KEY_TYPE_ROUTERINFO)) {
                        if (_log.shouldWarn()) {
                            _log.warn("Closest hash for a search is not a router -> Skipping it" +
                                      " * Peer: [" + peer.toShortBase64() + "] * Entry: " +
                                      ds.getClass().getName());
                        }
                        _state.replyTimeout(peer);
                    } else {
                        RouterInfo ri = (RouterInfo)ds;
                        if (!FloodfillNetworkDatabaseFacade.isFloodfill(ri)) {
                            _floodfillPeersExhausted = true;
                            if (onlyFloodfill) {continue;}
                        }
                        if (ri.isHidden()) { /* ignored */ } // don't bother
                        else {
                            _state.addPending(peer);
                            sendSearch((RouterInfo)ds);
                            sent++;
                        }
                    }
                }
            }
        }
    }

    /** <p>Requeue pending. */
    private void requeuePending() {
        // timeout/2 to average things out (midway through)
        long perPeerTimeout = getPerPeerTimeoutMs()/2;
        if (perPeerTimeout < REQUEUE_DELAY) {requeuePending(perPeerTimeout);}
        else {requeuePending(REQUEUE_DELAY);}
    }

    /**
     * <p>Requeue pending.
     *
     * @param ms delay from now before the requeue job runs, in milliseconds
     */
    private void requeuePending(long ms) {
        if (_pendingRequeueJob == null) {
            _pendingRequeueJob = new RequeuePending(getContext());
        }
        long now = getContext().clock().now();
        if (_pendingRequeueJob.getTiming().getStartAfter() < now) {
            _pendingRequeueJob.getTiming().setStartAfter(now+ms);
        }
        getContext().jobQueue().addJob(_pendingRequeueJob);
    }

    /** <p>Job that re-invokes searchNext after a delay. */
    private class RequeuePending extends JobImpl {
        /**
         * <p>Requeue job that re-invokes searchNext.
         *
         * @param enclosingContext the router context
         */
        public RequeuePending(RouterContext enclosingContext) {
            super(enclosingContext);
        }
        public String getName() {return "Requeue Search with Pending";}
        /** <p>Re-invoke searchNext to check pending replies. */
        public void runJob() {searchNext();}
    }

    /**
     * <p>Hash structures for routers we want to check next.  This is the 'interesting' part of
     * the algorithm.  But to keep you on your toes, we've refactored it to the PeerSelector.selectNearestExplicit.
     *
     * @param key the hash being searched for, converted to a routing key first
     * @param numClosest maximum number of routers to return
     * @param alreadyChecked routers already queried, excluded from the result
     * @return ordered list of Hash objects
     */
    private List<Hash> getClosestRouters(Hash key, int numClosest, Set<Hash> alreadyChecked) {
        Hash rkey = getContext().routingKeyGenerator().getRoutingKey(key);
        if (_log.shouldDebug()) {
            _log.debug("Checked current routing key [" + rkey.toShortBase64() +
                       "] for [" + key.toShortBase64() + "]");
        }
        return _peerSelector.selectNearestExplicit(rkey, numClosest, alreadyChecked, _facade.getKBuckets());
    }

    /**
     * <p>Send a search to the given peer.
     *
     * @param router peer to query; ignored if it is us, and otherwise routed
     * through a tunnel unless an established session to it makes a
     * direct send cheaper
     */
    protected void sendSearch(RouterInfo router) {
        if (router.getIdentity().equals(getContext().router().getRouterInfo().getIdentity())) {
            // don't search ourselves
            if (_log.shouldError()) {_log.error("Don't send search to ourselves - why did we try?");}
            return;
        } else {
            if (_log.shouldInfo()) {
                _log.info("Search for [" + _state.getTarget().toShortBase64() +
                          "] sent to [" + router.getIdentity().getHash().toShortBase64() +
                          "] -> Per-peer timeout " + DataHelper.formatDuration(getPerPeerTimeoutMs(router.getIdentity().calculateHash())));
            }
        }

        getContext().statManager().addRateData("netDb.searchMessageCount", 1);

        // To minimize connection congestion, send RI lokups through exploratory tunnels if not connected.
        // To minimize crypto overhead and response latency, send RI lookups directly if connected.
        // But not too likely since we don't explore when we're floodfill.
        // Always send LS lookups thru expl tunnels.
        // But this is never used for LSes...

        if (_isLease || !getContext().commSystem().isEstablished(router.getIdentity().calculateHash())) {
            sendLeaseSearch(router);
        } else {sendRouterSearch(router);}
    }

    /**
     * <p>We're (probably) searching for a LeaseSet, so to be (overly) cautious, we're sending
     * the request out through a tunnel w/ reply back through another tunnel.
     *
     * @param router peer to query, which must have both an inbound exploratory
     *               tunnel for replies and an outbound exploratory tunnel
     *               available or the peer is marked failed
     */
    protected void sendLeaseSearch(RouterInfo router) {
        Hash to = router.getIdentity().getHash();
        TunnelInfo inTunnel = getContext().tunnelManager().selectInboundExploratoryTunnel(to);
        if (inTunnel == null) {
            if (_log.shouldWarn())
                _log.warn("No inbound tunnel to receive search replies -> Failing the search");
            getContext().jobQueue().addJob(new FailedJob(getContext(), router));
            return;
        }
        TunnelId inTunnelId = inTunnel.getReceiveTunnelId(0);
        int timeout = getPerPeerTimeoutMs(to);
        long expiration = getContext().clock().now() + timeout;

        I2NPMessage msg = buildMessage(inTunnelId, inTunnel.getPeer(0), expiration, router);
        if (msg == null) {
            getContext().jobQueue().addJob(new FailedJob(getContext(), router));
            return;
        }

        TunnelInfo outTunnel = getContext().tunnelManager().selectOutboundExploratoryTunnel(to);
        if (outTunnel == null) {
            if (_log.shouldWarn())
                _log.warn("No outbound tunnel to send the search through -> Failing the search");
            getContext().jobQueue().addJob(new FailedJob(getContext(), router));
            return;
        }
        TunnelId outTunnelId = outTunnel.getSendTunnelId(0);

        if (_log.shouldDebug()) {
            _log.debug("Sending search to [" + to.toShortBase64() + "] for [" +
                       getState().getTarget().toShortBase32() + "] -> Replies come back through [" +
                       inTunnel.getPeer(0).toShortBase64() + "]\n* TunnelID: " + inTunnelId);
        }

        SearchMessageSelector sel = new SearchMessageSelector(getContext(), router, _expiration, _state);
        SearchUpdateReplyFoundJob reply = new SearchUpdateReplyFoundJob(getContext(), router, _state, _facade,
                                                                        this, outTunnel, inTunnel);

        if (FloodfillNetworkDatabaseFacade.isFloodfill(router)) {_floodfillSearchesOutstanding++;}
        getContext().messageRegistry().registerPending(sel, reply, new FailedJob(getContext(), router));
        // TODO pass a priority to the dispatcher
        getContext().tunnelDispatcher().dispatchOutbound(msg, outTunnelId, to);
    }

    /**
     * <p>We're searching for a router, so we can just send direct.
     *
     * @param router peer to query directly, using its own recorded timeout and
     * sending no reply tunnel
     */
    protected void sendRouterSearch(RouterInfo router) {
        Hash to = router.getIdentity().getHash();
        int timeout = _facade.getPeerTimeout(to);
        long expiration = getContext().clock().now() + timeout;

        // Use the 4-arg one so we pick up the override in ExploreJob
        I2NPMessage msg = buildMessage(null, getContext().routerHash(), expiration, router);
        if (msg == null) {
            if (_log.shouldWarn()) {_log.warn("Failed to create DatabaseLookupMessage to [" + router.getHash().toShortBase64() + ']');}
            getContext().jobQueue().addJob(new FailedJob(getContext(), router));
            return;
        }

        if (_log.shouldDebug()) {
            _log.debug("Sending router search directly to [" + to.toShortBase64() +
                       "] for [" + _state.getTarget().toShortBase64() + "]");
        }
        SearchMessageSelector sel = new SearchMessageSelector(getContext(), router, _expiration, _state);
        SearchUpdateReplyFoundJob reply = new SearchUpdateReplyFoundJob(getContext(), router, _state, _facade, this);
        if (_facade.isClientDb()) {
            _log.error("SendMessageDirectJob in the client NetDb -> Dropping it * Message: " + msg);
            return;
        }
        SendMessageDirectJob j = new SendMessageDirectJob(getContext(), msg, to,
                                                          reply, new FailedJob(getContext(), router), sel, timeout,
                                                          OutNetMessage.PRIORITY_EXPLORATORY, _msgIDBloomXor);
        if (FloodfillNetworkDatabaseFacade.isFloodfill(router)) {_floodfillSearchesOutstanding++;}
        j.runJob();
    }

    /**
     * <p>Build the database search message.
     *
     * @param replyTunnelId tunnel to receive replies through
     * @param replyGateway gateway for the reply tunnel
     * @param expiration when the search should stop
     * @param peer unused here; see {@link ExploreJob} extension
     *
     * @return the message to send to the peer; the base implementation always
     * throws, while ExploreJob returns a lookup message for the search
     * key, wrapped for encryption when the reply tunnel requires it
     */
    protected I2NPMessage buildMessage(TunnelId replyTunnelId, Hash replyGateway, long expiration, RouterInfo peer) {
        throw new UnsupportedOperationException("See ExploreJob");
    }

    /**
     * <p>Found a reply.
     *
     * @param message search reply received from the peer
     * @param peer router hash that sent it, which is cleared from the pending
     * set and recorded as having replied
     */
    void replyFound(DatabaseSearchReplyMessage message, Hash peer) {
        long duration = _state.replyFound(peer);
        // this processing can take a while, so split 'er up
        if (_log.shouldDebug())
            _log.debug("Starting a Search ReplyJob -> Peer: [" + peer.toShortBase64() + ']'
                       + " * Search key: [" + message.getSearchKey().toShortBase64() + ']'
                       + " * Facade: " + _facade);
        getContext().jobQueue().addJob(new SearchReplyJob(getContext(), this, message, peer, duration));
    }

    /**
     * <p>We've gotten a search reply that contained the specified
     * number of peers that we didn't know about before.
     *
     * @param numNewPeers count of previously unknown peers the reply carried;
     *                    ignored here, subclasses use it to record the discovery
     */
    protected void newPeersFound(int numNewPeers) { /* No-op - intentionally empty */ }

    /**
     * <p>Called when a particular peer failed to respond before the timeout was
     * reached, or if the peer could not be contacted at all.
     *
     */
    protected class FailedJob extends JobImpl {
        /** <p>Peer hash. */
        private Hash _peer;
        /** <p>Floodfill flag. */
        private boolean _isFloodfill;
        /** <p>Penalize peer flag. */
        private boolean _penalizePeer;
        /** <p>Sent time. */
        private long _sentOn;
        /**
         * <p>Mark the peer as failed for this search.
         *
         * @param enclosingContext the router context
         * @param peer peer that was sent the search and is penalized on timeout
         */
        public FailedJob(RouterContext enclosingContext, RouterInfo peer) {
            this(enclosingContext, peer, true);
        }
        /**
         * <p>Allow the choice as to whether failed searches should count against
         * the peer (such as if we search for a random key).
         *
         * @param enclosingContext router context for the job queue and clock
         * @param peer peer the search was sent to, which is marked failed when
         * the timeout runs out
         * @param penalizePeer true to record the timeout against the peer
         * profile, false for searches of a random key
         */
        public FailedJob(RouterContext enclosingContext, RouterInfo peer, boolean penalizePeer) {
            super(enclosingContext);
            _penalizePeer = penalizePeer;
            _peer = peer.getIdentity().getHash();
            _sentOn = enclosingContext.clock().now();
            _isFloodfill = FloodfillNetworkDatabaseFacade.isFloodfill(peer);
        }
        /** <p>Notify the search of a peer timeout and optionally penalize. */
        public void runJob() {
            if (_isFloodfill) {_floodfillSearchesOutstanding--;}
            if (_state.completed()) {return;}
            _state.replyTimeout(_peer);
            if (_penalizePeer) {
                if (_log.shouldInfo()) {
                    _log.info("Penalizing [" +  _peer.toShortBase64() + "] for search timeout after " +
                              (getContext().clock().now() - _sentOn) + "ms");
                }
                getContext().profileManager().dbLookupFailed(_peer);
            } else {
                if (_log.shouldInfo()) {
                    _log.info("NOT penalizing [" + _peer.toShortBase64() + "] for search timeout");
                }
            }
            getContext().statManager().addRateData("netDb.failedPeers", 1);
            searchNext();
        }
        public String getName() {return "Timeout Kademlia Search";}
    }

    /**
     * <p>Search was totally successful.
     */
    private void succeed() {
        if (_log.shouldInfo()) {
            _log.info("Successful search for [" + _state.getTarget().toShortBase64() +
                      "] after " + _state.getAttemptedSize() + " peers queried");
        }
        if (_log.shouldDebug()) {_log.debug("" + _state);}

        if (_keepStats) {
            long time = getContext().clock().now() - _state.getWhenStarted();
            getContext().statManager().addRateData("netDb.successTime", time);
            getContext().statManager().addRateData("netDb.successPeers", _state.getAttemptedSize(), time);
        }

        if (_isLease) {
            LeaseSet newest = _state.getNewestLeaseSet();
            if (newest != null) {
                Hash key = newest.getHash();
                if (_state.shouldUpdateStored(newest)) {
                    _state.setStoredLeaseDate(newest.getLatestLeaseDate());
                    _facade.store(key, newest);
                    if (_log.shouldInfo()) {
                        _log.info("Updated LeaseSet for [" + key.toShortBase64() +
                                  "] -> Newest lease: " +
                                  SearchState.leaseAge(newest.getLatestLeaseDate(),
                                                       getContext().clock().now()));
                    }
                }
            }
        }

        if (_onSuccess != null) {getContext().jobQueue().addJob(_onSuccess);}

        _facade.searchComplete(_state.getTarget());
        handleDeferred(true);
        resend();
    }

    /**
     * <p>After a successful search for a leaseSet, we resend that leaseSet to all
     * of the peers we tried and failed to query.  This var bounds how many of
     * those peers will get the data, in case a search had to crawl about
     * substantially. Tunable via the Tuner ({@code netdb.leaseResendCount}).
     * @since 0.9.71+
     */
    private static volatile int MAX_LEASE_RESEND = 8;

    /**
     * <p>The current max peers that get a lease republish after a search.
     * @return the max peers
     * @since 0.9.71+
     */
    public static int getLeaseResendCount() { return MAX_LEASE_RESEND; }

    /**
     * <p>Max peers that get a lease republish after a search. Tuner may call this.
     * @param val clamped to [5, 10]
     * @since 0.9.71+
     */
    public static void setLeaseResendCount(int val) {
        MAX_LEASE_RESEND = Math.max(5, Math.min(10, val));
    }

    /**
     * <p>Should we republish a routerInfo received?  Probably not worthwhile, since
     * routerInfo entries should be very easy to find.
     *
     */
    private static final boolean SHOULD_RESEND_ROUTERINFO = false;

    /**
     * <p>After we get the data we were searching for, rebroadcast it to the peers
     * we would query first if we were to search for it again (healing the network).
     *
     */
    private void resend() {
        DatabaseEntry ds = _facade.lookupLeaseSetLocally(_state.getTarget());
        if (ds == null) {
            if (SHOULD_RESEND_ROUTERINFO) {
                ds = _facade.lookupRouterInfoLocally(_state.getTarget());
                if (ds != null) {
                    _facade.sendStore(_state.getTarget(), ds, null, null, RESEND_TIMEOUT, _state.getSuccessful());
                }
            }
        } else {
            Set<Hash> sendTo = _state.getRepliedPeers(); // _state.getFailed();
            sendTo.addAll(_state.getPending());
            int numSent = 0;
            for (Hash peer : sendTo) {
                RouterInfo peerInfo = _facade.lookupRouterInfoLocally(peer);
                if (peerInfo == null) {continue;}
                if (resend(peerInfo, (LeaseSet)ds)) {numSent++;}
                if (numSent >= MAX_LEASE_RESEND) {break;}
            }
            getContext().statManager().addRateData("netDb.republishQuantity", numSent, numSent);
        }
    }

    /**
     * <p>Resend the leaseSet to the peer who had previously failed to
     * provide us with the data when we asked them.
     *
     * @param toPeer the peer that previously failed to store the lease set
     * @param ls the lease set to resend to that peer
     * @return true if dispatched via an outbound exploratory tunnel, false if none was available
     */
    private boolean resend(RouterInfo toPeer, LeaseSet ls) {
        Hash to = toPeer.getIdentity().getHash();
        DatabaseStoreMessage msg = new DatabaseStoreMessage(getContext());
        msg.setEntry(ls);
        msg.setMessageExpiration(getContext().clock().now() + RESEND_TIMEOUT);

        TunnelInfo outTunnel = getContext().tunnelManager().selectOutboundExploratoryTunnel(to);

        if (outTunnel != null) {
            if (_log.shouldInfo()) {
                _log.info("Resending LeaseSet to [" + to.toShortBase64() + "] via " + outTunnel);
            }
            // TODO pass a priority to the dispatcher
            getContext().tunnelDispatcher().dispatchOutbound(msg, outTunnel.getSendTunnelId(0), null, to);
            return true;
        } else {
            if (_log.shouldWarn()) {_log.warn("Unable to resend a LeaseSet -> No Outbound Exploratory tunnels");}
            return false;
        }
    }

    /**
     * <p>Search totally failed.
     */
    protected void fail() {
        if (isLocal()) {
            if (_log.shouldError()) {
                _log.error("Search failed even though the target is local [" +
                           _state.getTarget().toShortBase64() + ']');
            }
            succeed();
            return;
        }

        if (_log.shouldInfo()) {
            _log.info("Search for [" + _state.getTarget().toShortBase64() + "] failed");
        }

        long time = getContext().clock().now() - _state.getWhenStarted();
        int attempted = _state.getAttemptedSize();
        getContext().statManager().addRateData("netDb.failedAttemptedPeers", attempted, time);

        if (_keepStats) {
            getContext().statManager().addRateData("netDb.failedTime", time);
        }
        if (_onFailure != null) {getContext().jobQueue().addJob(_onFailure);}
        _facade.searchComplete(_state.getTarget());
        handleDeferred(false);
    }

    /**
     * <p>Add a deferred search to run on completion of this search.
     *
     * @param onFind job to run if this search succeeds
     * @param onFail job to run if this search fails, or is still unfinished when
     *               the deadline passes
     * @param expiration absolute time in ms since the epoch after which the
     *                   deferred search is failed rather than waited on
     * @param isLease whether the deferred search targets a LeaseSet, forwarded
     *                to the replacement search if this one has already completed
     * @return how many searches are now deferred, or 0 if this search had already
     *         completed, in which case a replacement search is started instead
     */
    public int addDeferred(Job onFind, Job onFail, long expiration, boolean isLease) {
        Search search = new Search(onFind, onFail, expiration, isLease);
        boolean ok = true;
        int deferred = 0;
        synchronized (_deferredSearches) {
            if (_deferredCleared) {ok = false;}
            else {_deferredSearches.add(search);}
            deferred = _deferredSearches.size();
        }

        if (!ok) {
            // race between adding deferred and search completing
            if (_log.shouldWarn()) {
                _log.warn("Deferred search raced with search completion -> Retrying the search" +
                      "\n* Our callback: " + _onSuccess + " * New callback: " + onFind);
            }
            // the following /shouldn't/ be necessary, but it doesn't hurt
            _facade.searchComplete(_state.getTarget());
            _facade.search(_state.getTarget(), onFind, onFail, expiration - getContext().clock().now(), isLease);
            return 0;
        } else {return deferred;}
    }

    /**
     * <p>Handle deferred.
     *
     * @param success true if the search that just finished succeeded, deciding whether
     *                the deferred searches run their find or fail callbacks
     */
    private void handleDeferred(boolean success) {
        List<Search> deferred = null;
        synchronized (_deferredSearches) {
            if (!_deferredSearches.isEmpty()) {
                deferred = new ArrayList<>(_deferredSearches);
                _deferredSearches.clear();
            }
            _deferredCleared = true;
        }
        if (deferred != null) {
            long now = getContext().clock().now();
            for (int i = 0; i < deferred.size(); i++) {
                Search cur = deferred.get(i);
                if (cur.getExpiration() < now)
                    getContext().jobQueue().addJob(cur.getOnFail());
                else if (success)
                    getContext().jobQueue().addJob(cur.getOnFind());
                else // failed search, not yet expired, but it took too long to reasonably continue
                    getContext().jobQueue().addJob(cur.getOnFail());
            }
        }
    }

    /** <p>Holds callbacks and expiration for a deferred search. */
    private static class Search {
        /** <p>On find. */
        private final Job _onFind;
        /** <p>On fail. */
        private final Job _onFail;
        /** <p>Expiration time. */
        private final long _expiration;

        /**
         * <p>Search callbacks and deadline.
         *
         * @param onFind success callback
         * @param onFail failure callback
         * @param expiration when the search expires, on the context clock
         * @param isLease whether target is a LeaseSet
         */
        public Search(Job onFind, Job onFail, long expiration, boolean isLease) {
            _onFind = onFind;
            _onFail = onFail;
            _expiration = expiration;
        }
        /**
         * <p>The job scheduled when the search finds the hash.
         *
         * @return the job to run on success, null if there is none
         */
        public Job getOnFind() {return _onFind;}
        /**
         * <p>The job scheduled when the search fails.
         *
         * @return the job to run on failure, null if there is none
         */
        public Job getOnFail() {return _onFail;}
        /**
         * <p>When the search is abandoned if nothing has answered.
         *
         * @return the deadline, in ms
         */
        public long getExpiration() {return _expiration;}
    }

    public String getName() {return "Start Kademlia NetDb Search";}

    /**
     * <p>Describe the search, and how long it has been running, for the logs.
     *
     * @return the job id and class name, then the time since the search started
     */
    @Override
    public String toString() {
        return super.toString() + " started "
               + DataHelper.formatDuration((getContext().clock().now() - _startedOn)) + " ago";
    }

    /**
     * <p>Whether the peer was already queried.
     *
     * @param peer router hash to look for in the attempted set
     * @return true if peer was already queried
     */
    boolean wasAttempted(Hash peer) {return _state.wasAttempted(peer);}

    /**
     * <p>The timeout this search was created with, for other netdb classes.
     *
     * @return the duration in ms, added to the start time to get the expiration
     */
    long timeoutMs() {return _timeoutMs;}

    /**
     * <p>Adds a peer to the search.
     *
     * @param peer router hash to add to the kbuckets, and to queue for
     *             exploration if it was not already there
     * @return true if peer was new
     */
    boolean add(Hash peer) {
        // Verify-before-add: a peer merely listed in a DSRM has never
        // answered us, so route through the facade policy — direct-contact
        // gate now, bucket promotion via the probe cycle once it answers.
        boolean rv = _facade.addContact(peer);
        if (rv) {
            if (_log.shouldDebug())
                _log.debug("Deferring search for " + peer.toShortBase64() + " until next cycle");
            Set<Hash> s = Collections.singleton(peer);
            _facade.queueForExploration(s);
        }
        return rv;
    }

    /** <p>Decrement the count of outstanding floodfill searches. */
    void decrementOutstandingFloodfillSearches() {_floodfillSearchesOutstanding--;}
}

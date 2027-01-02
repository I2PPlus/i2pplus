package net.i2p.router.networkdb.kademlia;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import net.i2p.crypto.EncType;
import net.i2p.crypto.SigType;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.DatabaseLookupMessage;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.kademlia.KBucketSet;
import net.i2p.router.Job;
import net.i2p.router.JobImpl;
import net.i2p.router.LeaseSetKeys;
import net.i2p.router.OutNetMessage;
import net.i2p.router.ReplyJob;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.router.tunnel.pool.ConnectChecker;
import net.i2p.router.tunnel.pool.TunnelPool;
import net.i2p.util.Log;
import net.i2p.util.VersionComparator;

/**
 * <p>Abstract base class for network database store operations.
 * <p>
 * Handles the process of storing database entries (RouterInfo or LeaseSet) to floodfill peers
 * with configurable parallelization, redundancy, and timeout handling. Supports both direct
 * and tunnel-based delivery with garlic encryption for client data.
 * <p>
 * All store operations through this class request a reply to confirm successful delivery.
 * Unused directly - see {@link FloodfillStoreJob} for the concrete implementation.
 */
abstract class StoreJob extends JobImpl {
    /** <p>Logger for this class. */
    protected final Log _log;
    /** <p>Reference to the network database facade. */
    private final KademliaNetworkDatabaseFacade _facade;
    /** <p>Current state of the store operation. */
    protected final StoreState _state;
    /** <p>Job to run on successful store. */
    private final Job _onSuccess;
    /** <p>Job to run on failed store. */
    private final Job _onFailure;
    /** <p>Timeout in milliseconds for the store operation. */
    private final long _timeoutMs;
    /** <p>Expiration time for the store operation. */
    private final long _expiration;
    /** <p>Peer selector for choosing floodfill participants. */
    private final PeerSelector _peerSelector;
    /** <p>Checks if we can connect to a peer directly. */
    private final ConnectChecker _connectChecker;
    /** <p>Bitmask for connection types we can use (IPv4, IPv6, etc.). */
    private final int _connectMask;
    /** <p>Lookups sent at a time. */
    private static final int PARALLELIZATION = 8;
    /** <p>Peers the data should end up stored on. */
    private static final int REDUNDANCY = 8;
    /** <p>Priority of this router's own netdb store. */
    private static final int STORE_PRIORITY = OutNetMessage.PRIORITY_MY_NETDB_STORE;

    /**
     * <p>Send a data structure to the floodfills.
     *
     * @param context the router context
     * @param facade the network database facade
     * @param key the hash the data is to be stored under
     * @param data the data to store
     * @param onSuccess job to run on success
     * @param onFailure job to run on failure
     * @param timeoutMs timeout in milliseconds
     */
    public StoreJob(RouterContext context, KademliaNetworkDatabaseFacade facade, Hash key,
                    DatabaseEntry data, Job onSuccess, Job onFailure, long timeoutMs) {
        this(context, facade, key, data, onSuccess, onFailure, timeoutMs, null);
    }

    /**
     * <p>Send a data structure to the floodfills, skipping certain peers.
     *
     * @param context the router context
     * @param facade the network database facade
     * @param key the hash the data is to be stored under
     * @param data the data to store
     * @param onSuccess job to run on success
     * @param onFailure job to run on failure
     * @param timeoutMs timeout in milliseconds
     * @param toSkip set of peer hashes of people we don't want to send the data to (e.g. we
     * already know they have it).  This can be null.
     */
    public StoreJob(RouterContext context, KademliaNetworkDatabaseFacade facade, Hash key,
                    DatabaseEntry data, Job onSuccess, Job onFailure, long timeoutMs, Set<Hash> toSkip) {
        super(context);
        _log = context.logManager().getLog(StoreJob.class);
        _facade = facade;
        _state = new StoreState(getContext(), key, data, toSkip);
        _onSuccess = onSuccess;
        _onFailure = onFailure;
        _timeoutMs = timeoutMs;
        _expiration = context.clock().now() + timeoutMs;
        _peerSelector = facade.getPeerSelector();
        if (data.isLeaseSet()) {
            _connectChecker = null;
            _connectMask = 0;
        } else {
            _connectChecker = new ConnectChecker(context);
            RouterInfo us = context.router().getRouterInfo();
            if (us != null) {_connectMask = _connectChecker.getOutboundMask(us);}
            else {_connectMask = ConnectChecker.ANY_V4;}
        }
        if (_log.shouldDebug()) {
            _log.debug(_facade + " -> New store job\n* " + data);
        }
    }

    /**
     * <p>Name of this job for logging and debugging.
     *
     * @return job name
     */
    public String getName() {return "Process Kademlia NetDb Store";}
    /**
     * <p>Execute the job to start sending to the next batch of peers.
     */
    public void runJob() {sendNext();}
    /**
     * <p>Check if the store operation has expired.
     *
     * @return true if the operation has timed out
     */
    private boolean isExpired() {return getContext().clock().now() >= _expiration;}
    /** <p>Most peers one store job sends to in total. */
    private static final int MAX_PEERS_SENT = 8;
    /** <p>Pause before the next batch of sends: 1 second. */
    private static final int RESEND_DELAY = 1000; // upstream is 3s

    /**
     * <p>Send the key to the next batch of peers.
     * <p>
     * Synchronized to enforce parallelization limits and prevent dups.
     */
    private void sendNext() {
        if (_state.completed()) {
            if (_log.shouldInfo()) {_log.info("Already completed submission of key to floodfills");}
            return;
        }
        if (isExpired()) {
            _state.complete(true);
            if (_log.shouldInfo()) {_log.info("Send key expired (Timeout: " + DataHelper.formatDuration(_timeoutMs) + ")");}
            fail();
        } else if (_state.getAttemptedCount() > MAX_PEERS_SENT) {
            _state.complete(true);
            if (_log.shouldInfo()) {_log.info("Key sent to maximum number of peers (" + MAX_PEERS_SENT + ")");}
            fail();
        } else {
            if (_log.shouldDebug()) {_log.debug("Sending: " + _state);}
            continueSending();
        }
    }

    /**
     * <p>Maximum number of parallel store operations.
     * Note: Overridden in Floodfill Search Job.
     *
     * @return number of messages to send simultaneously
     */
    protected int getParallelization() {return PARALLELIZATION;}

    /**
     * <p>Required redundancy level for successful store.
     * Note: Overridden in Floodfill Search Job.
     *
     * @return number of peers that must receive the data
     */
    protected int getRedundancy() {return REDUNDANCY;}

    /**
     * <p>Send a series of searches to the next available peers as selected by
     * the routing table, but making sure no more than PARALLELIZATION are outstanding
     * at any time
     * <p>
     * Caller should synchronize to enforce parallelization limits and prevent dups.
     */
    private synchronized void continueSending() {
        if (_state.completed()) return;
        int toCheck = getParallelization() - _state.getPendingCount();
        if (toCheck <= 0) {
            if (_log.shouldDebug()) {_log.debug("Too many store messages pending");} // too many already pending
            return;
        }
        if (toCheck > getParallelization()) {toCheck = getParallelization();}

        // We are going to send the RouterInfo directly, rather than through a lease,
        // so select a floodfill peer we are already connected to.
        // This will help minimize active connections for floodfill peers and allow
        // the network to scale.
        // Perhaps the ultimate solution is to send RouterInfos through a lease also.
        List<Hash> closestHashes;
        closestHashes = getClosestFloodfillRouters(_state.getTarget(), toCheck, _state.getAttempted());
        if ((closestHashes == null) || (closestHashes.isEmpty())) {
            if (_state.getPendingCount() <= 0) {
                if (_log.shouldInfo()) {
                    _log.info("[" + _facade + "] -> No more peers left and none pending");
                }
                fail();
            } else {
                if (_log.shouldInfo()) {
                    _log.info("[" + _facade + "] -> No more peers left, waiting on " +
                              _state.getPendingCount() + " pending replies");
                }
            }
        } else {
            int queued = 0;
            int skipped = 0;
            int type = _state.getData().getType();
            final boolean isls = DatabaseEntry.isLeaseSet(type);
            final SigType lsSigType = (isls && type != DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) ?
                                      _state.getData().getKeysAndCert().getSigningPublicKey().getType() :
                                      null;
            for (Hash peer : closestHashes) {
                DatabaseEntry ds;
                if (_facade.isClientDb()) {
                    ds = ((FloodfillNetworkDatabaseFacade) getContext().netDb()).getDataStore().get(peer);
                } else {ds = _facade.getDataStore().get(peer);}
                if ((ds == null) || !(ds.getType() == DatabaseEntry.KEY_TYPE_ROUTERINFO)) {
                    if (_log.shouldInfo()) {
                        _log.info("Closest hash for a store is not a router -> Skipping it" +
                                  " * Peer: [" + peer.toShortBase64() + "] * Entry: " + ds);
                    }
                    _state.addSkipped(peer);
                    skipped++;
                } else if (!shouldStoreTo((RouterInfo)ds)) {
                    if (_log.shouldInfo()) {
                        _log.info("Skipping old Router [" + peer.toShortBase64() + "]");
                    }
                    _state.addSkipped(peer);
                    skipped++;
                } else if ((type == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2 || lsSigType == SigType.RedDSA_SHA512_Ed25519) && !shouldStoreEncLS2To((RouterInfo)ds)) {
                    if (_log.shouldInfo()) {
                        _log.info("Skipping Router [" + peer.toShortBase64() + "] -> No support for encrypted LS2/RedDSA");
                    }
                    _state.addSkipped(peer);
                    skipped++;
                } else {
                    int peerTimeout = _facade.getPeerTimeout(peer);
                    if (_log.shouldInfo()) {
                        int attempts = _state.getAttemptedCount() + 1;
                        _log.info(Log.packRow("Sending key [" + _state.getTarget().toShortBase32() +
                                              "] -> Storing it on the closest peers",
                                              attempts > 1 ? "Attempt: " + attempts : null,
                                              "To: " + closestHashes));
                    }
                    _state.addPending(peer);
                    sendStore((RouterInfo)ds, peerTimeout);
                    queued++;
                }
            }
            if (queued == 0 && _state.getPendingCount() <= 0) {
                if (_log.shouldInfo()) {
                    _log.info("[" + _facade + "] -> No more peers left after skipping " + skipped + " and none pending");
                }
                getContext().jobQueue().addJob(new WaitJob(getContext())); // queue a job to go around again rather than recursing
            }
        }
    }

    /**
     * <p>Find the closest floodfill routers to a given key.
     *
     * @param key the target hash to find routers near
     * @param numClosest how many routers to return
     * @param alreadyChecked set of router hashes to skip
     * @return list of closest floodfill router hashes, empty if there are no KBuckets
     */
    private List<Hash> getClosestFloodfillRouters(Hash key, int numClosest, Set<Hash> alreadyChecked) {
        Hash rkey = getContext().routingKeyGenerator().getRoutingKey(key);
        KBucketSet<Hash> ks = _facade.getKBuckets();
        if (ks == null) return new ArrayList<>();
        return ((FloodfillPeerSelector)_peerSelector).selectFloodfillParticipants(rkey, numClosest, alreadyChecked, ks);
    }

    /** <p>Limit expiration for direct sends. */
    private static final int MAX_DIRECT_EXPIRATION = 20*1000;

    /**
     * <p>Send a store message directly to a peer.
     *
     * @param router the floodfill to send the store message to
     * @param responseTime timeout for the response in milliseconds
     */
    private void sendStore(RouterInfo router, int responseTime) {
        if (!_state.getTarget().equals(_state.getData().getHash())) {
            _log.error("Hash mismatch StoreJob");
            return;
        }
        if (router.getIdentity().equals(getContext().router().getRouterInfo().getIdentity())) { // don't send it to ourselves
            _log.error("Not attempting to send our RouterInfo to us -> Why did we try?");
            return;
        }

        DatabaseStoreMessage msg = new DatabaseStoreMessage(getContext());
        int type = _state.getData().getType();
        if (type == DatabaseEntry.KEY_TYPE_ROUTERINFO) {
            if (responseTime > MAX_DIRECT_EXPIRATION) {responseTime = MAX_DIRECT_EXPIRATION;}
        } else if (!DatabaseEntry.isLeaseSet(type)) {
            throw new IllegalArgumentException("Attempt to store an UNKNOWN data type! " + _state.getData());
        }
        msg.setEntry(_state.getData());
        long now = getContext().clock().now();
        msg.setMessageExpiration(now + _timeoutMs);

        long token = 1 + getContext().random().nextLong(I2NPMessage.MAX_ID_VALUE);
        msg.setReplyToken(token);

        sendStore(msg, router, now + responseTime);
    }

    /**
     * <p>Which tunnels carry a store message for a LeaseSet entry.
     * <p>Extracted from the branch order in {@link #sendStore} so the
     * anonymity-critical choice can be exercised without a facade, a peer or a
     * running store job.
     *
     * @since 0.9.72+
     */
    enum StoreRoute {
        /** <p>Through the client tunnels of the destination the store is for. */
        CLIENT,
        /** <p>Through this router's exploratory tunnels, for one of its own destinations. */
        EXPLORATORY,
        /** <p>Through exploratory tunnels, with the store wrapped before it is sent. */
        WRAPPED_EXPLORATORY
    }

    /**
     * <p>Pure decision: which tunnels carry a LeaseSet store.
     * <p>A LeaseSet for a destination we host must leave through that
     * destination's own client tunnels, garlic-wrapped as that client, so the
     * floodfill sees the identity the destination always uses. Sent out an
     * exploratory tunnel instead, the store ties that destination to this
     * router's exploratory traffic, which is what widens the fan-out costs:
     * eight stores on eight floodfills are eight chances to be correlated if
     * they do not all leave through the same client's tunnels.
     *
     * @param isClientDb true when the store is issued by a client sub-NetDb
     * @param ours true when the key is one of this router's own destinations
     * @param entryType the {@link DatabaseEntry} type being stored
     * @return the delivery route, never null
     * @since 0.9.72+
     */
    static StoreRoute leaseSetStoreRoute(boolean isClientDb, boolean ours, int entryType) {
        if (isClientDb) {return StoreRoute.CLIENT;}
        if (ours) {return StoreRoute.EXPLORATORY;}
        if (entryType == DatabaseEntry.KEY_TYPE_META_LS2) {return StoreRoute.WRAPPED_EXPLORATORY;}
        return StoreRoute.CLIENT;
    }

    /**
     * <p>Send a store message to a peer via the appropriate delivery method.
     *
     * @param msg the database store message to send
     * @param peer the router to send to
     * @param expiration when the message expires
     */
    private void sendStore(DatabaseStoreMessage msg, RouterInfo peer, long expiration) {
        RouterContext ctx = getContext();
        if (msg.getEntry().isLeaseSet()) {
            ctx.statManager().addRateData("netDb.storeLeaseSetSent", 1);
            StoreRoute route = leaseSetStoreRoute(_facade.isClientDb(),
                                                  ctx.keyRing().get(msg.getKey()) != null,
                                                  msg.getEntry().getType());
            switch (route) {
                case EXPLORATORY:
                    sendStoreThroughExploratory(msg, peer, expiration);
                    break;
                case WRAPPED_EXPLORATORY:
                    sendWrappedStoreThroughExploratory(msg, peer, expiration);
                    break;
                default:
                    sendStoreThroughClient(msg, peer, expiration);
                    break;
            }
        } else {
            ctx.statManager().addRateData("netDb.storeRouterInfoSent", 1);
            // Special handling if we're in the client context.
            // Otherwise, if we can't connect to peer directly,
            // just send it out an exploratory tunnel
            Hash h = peer.getIdentity().getHash();
            if (_facade.isClientDb()) {
                // If we're in the client netDb context, sending RI
                // should be rare.  Perhaps even forbidden.
                // For now, send it out through exploratory tunnels,
                // and issue a warning.
                sendStoreThroughExploratory(msg, peer, expiration);
                if (_log.shouldWarn()) {
                    _log.warn("[" + _facade + "] -> Sending a RouterInfo store through exploratory tunnels in the client context"
                              + "\n* To: [" + peer.getIdentity().getHash().toShortBase64() + "] * Message: " + msg);
                }
            }
            else if (ctx.commSystem().isEstablished(h) ||
                     (!ctx.commSystem().wasUnreachable(h) && _connectChecker.canConnect(_connectMask, peer))) {
                sendDirect(msg, peer, expiration);
            } else {sendStoreThroughExploratory(msg, peer, expiration);}
        }
    }

    /**
     * <p>Send a store message directly to a peer with direct reply.
     *
     * @param msg the database store message to send
     * @param peer the router to send to
     * @param expiration when the message expires
     */
    private void sendDirect(DatabaseStoreMessage msg, RouterInfo peer, long expiration) {
        if (_facade.isClientDb()) {
            _log.error("Direct DatabaseStoreMessage attempted in client context -> Not sent" +
                       " * MsgID: " + msg.getUniqueId());
            return;
        }

        msg.setReplyGateway(getContext().routerHash());

        Hash to = peer.getIdentity().getHash();
        _state.addPending(to);

        SendSuccessJob onReply = new SendSuccessJob(getContext(), peer);
        FailedJob onFail = new FailedJob(getContext(), peer, getContext().clock().now());
        StoreMessageSelector selector = new StoreMessageSelector(getContext(), getJobId(), peer, msg.getReplyToken(), expiration);

        // ToDo: Craft a nasty error message here if the _facade is not the floodfill facade.
        if (_log.shouldDebug()) {
            _log.debug("Sending store directly to [" + to.toShortBase64() + "]");
        }
        OutNetMessage m = new OutNetMessage(getContext(), msg, expiration, STORE_PRIORITY, peer);
        m.setOnFailedReplyJob(onFail);
        m.setOnFailedSendJob(onFail);
        m.setOnReplyJob(onReply);
        m.setReplySelector(selector);
        getContext().messageRegistry().registerPending(m);
        getContext().commSystem().processMessage(m);
    }

    /**
     * <p>Send it out through an exploratory tunnel,
     * with the reply to come back through an exploratory tunnel.
     * There is no garlic encryption added.
     *
     * @param msg the store message to send
     * @param peer the remote peer to store at
     * @param expiration when the message expires
     * @since 0.9.41 renamed from sendStoreThroughGarlic()
     */
    private void sendStoreThroughExploratory(DatabaseStoreMessage msg, RouterInfo peer, long expiration) {
        Hash to = peer.getIdentity().getHash();
        // For all tunnel selections, the first time we pick the tunnel with the far-end closest
        // to the target. After that we pick a random tunnel, or else we'd pick the
        // same tunnels every time.
        TunnelInfo replyTunnel;
        if (_state.getAttemptedCount() <= 1) {
            replyTunnel = getContext().tunnelManager().selectInboundExploratoryTunnel(to);
        } else {replyTunnel = getContext().tunnelManager().selectInboundTunnel();}
        if (replyTunnel == null) {
            reportNoTunnel(true, msg, null, to, true);
            return;
        }

        TunnelId replyTunnelId = replyTunnel.getReceiveTunnelId(0);
        msg.setReplyTunnel(replyTunnelId);
        msg.setReplyGateway(replyTunnel.getPeer(0));
        _state.addPending(to);
        TunnelInfo outTunnel;

        if (_state.getAttemptedCount() <= 1) {
            outTunnel = getContext().tunnelManager().selectOutboundExploratoryTunnel(to);
        } else {
            outTunnel = getContext().tunnelManager().selectOutboundTunnel();
        }
        if (outTunnel != null) {
            SendSuccessJob onReply = new SendSuccessJob(getContext(), peer, outTunnel, msg.getMessageSize());
            FailedJob onFail = new FailedJob(getContext(), peer, getContext().clock().now());
            StoreMessageSelector selector = new StoreMessageSelector(getContext(), getJobId(), peer, msg.getReplyToken(), expiration);

            if (_log.shouldDebug()) {
                _log.debug("Sending store to [" + to.toShortBase64() + "] via " + outTunnel + ": " + msg);
            }
            getContext().messageRegistry().registerPending(selector, onReply, onFail);
            getContext().tunnelDispatcher().dispatchOutbound(msg, outTunnel.getSendTunnelId(0), null, to);
        } else {
            reportNoTunnel(false, msg, null, to, false);
            fail();
        }
    }

    /**
     * <p>Send a leaseset store message out the client tunnel,
     * with the reply to come back through a client tunnel.
     * Stores are garlic encrypted to hide the identity from the OBEP.
     * <p>
     * This makes it harder for an exploratory OBEP or IBGW to correlate it
     * with one or more destinations. Since we are publishing the leaseset,
     * it's easy to find out that an IB tunnel belongs to this dest, and
     * it isn't much harder to do the same for an OB tunnel.
     * <p>
     * As a side benefit, client tunnels should be faster and more reliable than
     * exploratory tunnels.
     *
     * @param msg must contain a leaseset
     * @param peer the remote peer to store at
     * @param expiration when the message expires
     * @since 0.7.10
     */
    private void sendStoreThroughClient(DatabaseStoreMessage msg, RouterInfo peer, long expiration) {
        final RouterContext ctx = getContext();
        Hash client;
        int dstype = msg.getEntry().getType();
        if (dstype == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) {
            client = ((LeaseSet)msg.getEntry()).getDestination().calculateHash(); // get the real client hash
        } else {client = msg.getKey();}

        RouterIdentity ident = peer.getIdentity();
        Hash to = ident.getHash();
        // see comments in method above
        Hash replyGW;
        TunnelId replyTunnelId;
        if (dstype == DatabaseEntry.KEY_TYPE_LS2 || dstype == DatabaseEntry.KEY_TYPE_LEASESET) {
            // always pick the reply tunnel from the LS, they will be the newest,
            // probably still connected,
            // and it gives the ff flexibility to choose another one
            LeaseSet ls = (LeaseSet) msg.getEntry();
            Lease lease = pickReplyTunnel(ls, _state.getAttemptedCount(), to);
            replyGW = lease.getGateway();
            replyTunnelId = lease.getTunnelId();
        } else {
            TunnelInfo replyTunnel;
            if (_state.getAttemptedCount() <= 1) {replyTunnel = ctx.tunnelManager().selectInboundTunnel(client, to);}
            else {replyTunnel = ctx.tunnelManager().selectInboundTunnel(client);}
            if (replyTunnel == null) {
                reportNoTunnel(true, msg, client, to, false);
                fail();
                return;
            }
            replyTunnelId = replyTunnel.getReceiveTunnelId(0);
            replyGW = replyTunnel.getPeer(0);
        }
        msg.setReplyTunnel(replyTunnelId);
        msg.setReplyGateway(replyGW);

        TunnelInfo outTunnel;
        if (_state.getAttemptedCount() <= 1) {
            outTunnel = ctx.tunnelManager().selectOutboundTunnel(client, to);
        } else {
            outTunnel = ctx.tunnelManager().selectOutboundTunnel(client);
        }
        if (outTunnel != null) {
            I2NPMessage sent;
            LeaseSetKeys lsk = ctx.keyManager().getKeys(client);
            EncType type = ident.getPublicKey().getType();
            if (type == EncType.ELGAMAL_2048 &&
                (lsk == null || lsk.isSupported(EncType.ELGAMAL_2048))) {
                // garlic encrypt
                MessageWrapper.WrappedMessage wm = MessageWrapper.wrap(ctx, msg, client, peer);
                if (wm == null) {
                    if (_log.shouldWarn()) {
                        _log.warn("Failed garlic encrypting from client: [" + client.toShortBase32() + "]");
                    }
                    fail();
                    return;
                }
                sent = wm.getMessage();
                _state.addPending(to, wm);
            } else if (type == EncType.ECIES_X25519 || (lsk != null && lsk.isSupported(EncType.ECIES_X25519))) {
                sent = MessageWrapper.wrap(ctx, msg, peer); // force full ElG for ECIES-only
                if (sent == null) {
                    if (_log.shouldWarn()) {
                        _log.warn("Failed garlic encrypting from client: [" + client.toShortBase32() + "]");
                    }
                    fail();
                    return;
                }
                _state.addPending(to);
            } else {
                // Above are the only two enc types for now, won't get here.
                // Send it unencrypted.
                sent = msg;
                _state.addPending(to);
            }
            SendSuccessJob onReply = new SendSuccessJob(ctx, peer, outTunnel, sent.getMessageSize());
            FailedJob onFail = new FailedJob(ctx, peer, ctx.clock().now());
            StoreMessageSelector selector = new StoreMessageSelector(ctx, getJobId(), peer, msg.getReplyToken(), expiration);

            if (_log.shouldDebug()) {
                    _log.debug("Sending encrypted store -> " + sent +
                               "\n* To: [" + to.toShortBase64() + "] * Via: " + outTunnel +
                               " * Reply gateway: [" + replyGW.toShortBase64() +
                               "] * TunnelID: " + replyTunnelId);

            }
            ctx.messageRegistry().registerPending(selector, onReply, onFail);
            ctx.tunnelDispatcher().dispatchOutbound(sent, outTunnel.getSendTunnelId(0), null, to);
        } else {
            reportNoTunnel(false, msg, client, to, true);
            // continueSending() above did an addPending() so remove it here.
            // This means we will skip the peer next time, can't be helped for now
            // without modding StoreState
            _state.replyTimeout(to);
            Job waiter = new WaitJob(ctx);
            waiter.getTiming().setStartAfter(ctx.clock().now() + RESEND_DELAY);
            ctx.jobQueue().addJob(waiter);
        }
    }

    /**
     * <p>Report a DbStore that no tunnel could carry, naming the pool that came back
     * empty and what that pool held.
     * <p>
     * A deferred store is retried a second later, so a row that names nothing
     * cannot be acted on: it does not say whose tunnels were missing, nor whether
     * that pool has drained or is mid-rebuild. Both are printed here. The row is
     * throttled per destination so that one collapsed pool cannot spend the whole
     * log, and every attempt goes to a stat, so the throttling does not lose the
     * count.
     *
     * @param inbound true when it is the inbound direction that came back empty
     * @param msg the store that is not going out on this pass
     * @param client the destination whose pool was asked for, or null to ask the
     *               exploratory pool
     * @param to the peer the store was addressed to
     * @param deferred true when the store is tried again later, false when this
     *                 attempt is the last one
     * @since 0.9.72+
     */
    private void reportNoTunnel(boolean inbound, DatabaseStoreMessage msg, Hash client, Hash to, boolean deferred) {
        RouterContext ctx = getContext();
        ctx.statManager().addRateData("netDb.storeNoTunnel", 1);
        if (!_log.shouldWarn()) {return;}
        TunnelPool pool = client == null
            ? (inbound ? ctx.tunnelManager().getInboundExploratoryPool() : ctx.tunnelManager().getOutboundExploratoryPool())
            : (inbound ? ctx.tunnelManager().getInboundPool(client) : ctx.tunnelManager().getOutboundPool(client));
        String cause = noTunnelCause(inbound, pool != null ? pool.toString() : null, client, pool != null);
        String line = noTunnelLine(msg.getEntry().isLeaseSet() ? "a LeaseSet" : "a RouterInfo", deferred, to, cause,
                                   pool != null ? pool.getActiveTunnelCount() : -1,
                                   pool != null ? pool.getTestingTunnelCount() : 0,
                                   pool != null ? pool.getInProgressCount() : 0,
                                   pool != null ? pool.getSettings().getQuantity() : 0);
        _log.warnThrottled("dbstore-no-" + (inbound ? "inbound" : "outbound") + "-tunnel " +
                           (client != null ? client.toShortBase32() : "exploratory"), line);
    }

    /**
     * <p>The words for why no tunnel was there: the pool that was asked and came back
     * empty, or the pool that does not exist at all.
     * <p>
     * An exploratory pool names the direction in its own name, so it is not
     * repeated after it.
     * <p>
     * Pure decision: no context access, safe for unit tests.
     *
     * @param inbound true when it is the inbound direction that came back empty
     * @param poolName the pool's own name as the tunnel subsystem writes it, or null
     *                 when the destination has no pool at all
     * @param client the destination whose pool was asked for, or null to ask the
     *               exploratory pool
     * @param havePool true when a pool was found to report on
     * @return the words for the cause, to sit after the arrow
     * @since 0.9.72+
     */
    static String noTunnelCause(boolean inbound, String poolName, Hash client, boolean havePool) {
        String dir = inbound ? "inbound" : "outbound";
        if (!havePool) {
            // Only a destination can be without a pool; the exploratory pool is
            // always there.
            return "No " + dir + " pool for [" + client.toShortBase32() + ']';
        }
        if (poolName.endsWith("exploratory pool")) {
            return poolName + " has no tunnels";
        }
        return poolName + " has no " + dir + " tunnels";
    }

    /**
     * <p>Assemble the entry: what was being stored, what became of it, why, and then
     * the peer and the state of the pool that should have carried it on one
     * continuation line.
     * <p>
     * Pure decision: no context access, safe for unit tests.
     *
     * @param entry what the store carried, "a LeaseSet" or "a RouterInfo"
     * @param deferred true when the store is tried again later, false when this
     *                 attempt is the last one
     * @param to the peer the store was addressed to
     * @param cause the words for why no tunnel was there, from
     *              {@link #noTunnelCause}
     * @param active tunnels in that pool ready to carry a message, -1 when there is
     *               no pool to report on
     * @param testing tunnels in that pool still being verified
     * @param building tunnels in that pool still being built
     * @param quantity tunnels that pool wants
     * @return the entry, with the pool's state on a continuation line
     * @since 0.9.72+
     */
    static String noTunnelLine(String entry, boolean deferred, Hash to, String cause,
                               int active, int testing, int building, int quantity) {
        StringBuilder buf = new StringBuilder(128);
        buf.append("DbStore of ").append(entry).append(deferred ? " deferred" : " failed")
           .append(" -> ").append(cause)
           .append("\n* Peer: [").append(to.toShortBase64()).append(']');
        if (active >= 0) {
            buf.append(" * Tunnels: ").append(active).append(" of ").append(quantity)
               .append(" * Testing: ").append(testing).append(" * Building: ").append(building);
        }
        return buf.toString();
    }

    /**
     * <p>Pick a reply tunnel from a LeaseSet for the store response.
     *
     * @param ls the LeaseSet containing available tunnels
     * @param attempts number of previous attempts made
     * @param to the target hash for closest selection
     * @return the selected lease
     * @throws IllegalStateException if no leases are available
     */
    private Lease pickReplyTunnel(LeaseSet ls, int attempts, Hash to) {
        int c = ls.getLeaseCount();
        if (c <= 0) {throw new IllegalStateException();}
        if (c == 1) {return ls.getLease(0);}
        if (attempts > 1) {return ls.getLease(getContext().random().nextInt(c));}
        Lease[] leases = new Lease[c]; // pick closest
        for (int i = 0; i < c; i++) {leases[i] = ls.getLease(i);}
        Arrays.sort(leases, new LeaseComparator(to));
        return leases[0];
    }

    /**
     * <p>Compare leases by XOR distance to a target hash.
     *
     * @since 0.9.53 adapted from TunnelPool.TunnelInfoComparator
     */
    static class LeaseComparator implements Comparator<Lease>, Serializable {
        /** <p>The target hash for distance comparison. */
        private final byte[] _base;

        /**
         * <p>Create a comparator for a target hash.
         *
         * @param target key to compare distances with
         */
        public LeaseComparator(Hash target) {_base = target.getData();}

        /**
         * <p>Compare two leases by XOR distance to the target.
         *
         * @param lhs first lease to compare
         * @param rhs second lease to compare
         * @return negative if lhs is closer, positive if rhs is closer, 0 if equal
         */
        public int compare(Lease lhs, Lease rhs) {
            byte[] lhsb = lhs.getGateway().getData();
            byte[] rhsb = rhs.getGateway().getData();
            for (int i = 0; i < _base.length; i++) {
                int ld = (lhsb[i] ^ _base[i]) & 0xff;
                int rd = (rhsb[i] ^ _base[i]) & 0xff;
                if (ld < rd) {return -1;}
                if (ld > rd) {return 1;}
            }
            // latest-expiring first as a tie-breaker
            return compareEndTime(lhs.getEndTime(), rhs.getEndTime());
        }

        /**
         * <p>The tie-breaker for two leases equally distant from the target: the one
         * expiring later sorts first. Compared as longs, not as a cast difference —
         * these are epoch ms, and a difference wider than 24.8 days overflows an
         * int, flips sign and inverts the order. Package-visible for tests.
         *
         * @param lhsEndTime when the first lease ends, in ms
         * @param rhsEndTime when the second lease ends, in ms
         * @return negative if the first ends later, positive if the second does
         * @since 0.9.72+
         */
        static int compareEndTime(long lhsEndTime, long rhsEndTime) {
            return Long.compare(rhsEndTime, lhsEndTime);
        }
    }

    /**
     * <p>Send a leaseset store message out an exploratory tunnel,
     * with the reply to come back through a exploratory tunnel.
     * Stores are garlic encrypted to hide the identity from the OBEP.
     * <p>
     * Only for Meta LS2, for now.
     *
     * @param msg must contain a leaseset
     * @param peer the remote peer to store at
     * @param expiration when the message expires
     * @since 0.9.41
     */
    private void sendWrappedStoreThroughExploratory(DatabaseStoreMessage msg, RouterInfo peer, long expiration) {
        final RouterContext ctx = getContext();
        Hash to = peer.getIdentity().getHash();
        // see comments in method above
        TunnelInfo replyTunnel;
        if (_state.getAttemptedCount() <= 1) {
            replyTunnel = ctx.tunnelManager().selectInboundExploratoryTunnel(to);
        } else {
            replyTunnel = ctx.tunnelManager().selectInboundTunnel();
        }
        if (replyTunnel == null) {
            reportNoTunnel(true, msg, null, to, true);
            // continueSending() above did an addPending() so remove it here.
            // This means we will skip the peer next time, can't be helped for now
            // without modding StoreState
            _state.replyTimeout(to);
            Job waiter = new WaitJob(ctx);
            waiter.getTiming().setStartAfter(ctx.clock().now() + RESEND_DELAY);
            ctx.jobQueue().addJob(waiter);
            return;
        }
        TunnelId replyTunnelId = replyTunnel.getReceiveTunnelId(0);
        msg.setReplyTunnel(replyTunnelId);
        msg.setReplyGateway(replyTunnel.getPeer(0));

        TunnelInfo outTunnel;
        if (_state.getAttemptedCount() <= 1) {
            outTunnel = ctx.tunnelManager().selectOutboundExploratoryTunnel(to);
        } else {outTunnel = ctx.tunnelManager().selectOutboundTunnel();}
        if (outTunnel != null) {
            I2NPMessage sent;
            // garlic encrypt using router SKM
            EncType ptype = peer.getIdentity().getPublicKey().getType();
            EncType mtype = ctx.keyManager().getPublicKey().getType();
            if (ptype == EncType.ELGAMAL_2048 && mtype == EncType.ELGAMAL_2048) {
                MessageWrapper.WrappedMessage wm = MessageWrapper.wrap(ctx, msg, null, peer);
                if (wm == null) {
                    if (_log.shouldWarn()) {_log.warn("Garlic encryption failure");}
                    fail();
                    return;
                }
                sent = wm.getMessage();
                _state.addPending(to, wm);
            } else {
                sent = MessageWrapper.wrap(ctx, msg, peer);
                _state.addPending(to);
            }
            SendSuccessJob onReply = new SendSuccessJob(ctx, peer, outTunnel, sent.getMessageSize());
            FailedJob onFail = new FailedJob(ctx, peer, ctx.clock().now());
            StoreMessageSelector selector = new StoreMessageSelector(ctx, getJobId(), peer, msg.getReplyToken(), expiration);

            if (_log.shouldDebug()) {
                _log.debug("Sending encrypted store -> " + sent + " * To: [" +
                           to.toShortBase64() + "] * Via: " + outTunnel);
            }
            ctx.messageRegistry().registerPending(selector, onReply, onFail);
            ctx.tunnelDispatcher().dispatchOutbound(sent, outTunnel.getSendTunnelId(0), null, to);
        } else {
            reportNoTunnel(false, msg, null, to, true);
            // continueSending() above did an addPending() so remove it here.
            // This means we will skip the peer next time, can't be helped for now
            // without modding StoreState
            _state.replyTimeout(to);
            Job waiter = new WaitJob(ctx);
            waiter.getTiming().setStartAfter(ctx.clock().now() + RESEND_DELAY);
            ctx.jobQueue().addJob(waiter);
        }
    }

    /**
     * <p>A job that waits briefly before continuing to send store messages.
     *
     * @since 0.7.10
     */
    private class WaitJob extends JobImpl {
        /**
         * <p>Creates the wait job for this router.
         *
         * @param enclosingContext the router context the job runs on
         */
        public WaitJob(RouterContext enclosingContext) {super(enclosingContext);}
        /**
         * <p>Execute the wait and then continue sending.
         */
        public void runJob() {sendNext();}
        /**
         * <p>Name of this wait job.
         *
         * @return job name
         */
        public String getName() {return "Delay Kademlia Store Send";}
    }

    /**
     * <p>Short ECIES tunnel build messages (1.5.0).
     * @since 0.9.28
     */
    public static final String MIN_STORE_VERSION = "0.9.62";

    /**
     * <p>Is it new enough?
     *
     * @param ri the router info to check
     * @return true if the router is new enough
     * @since 0.9.33
     */
    static boolean shouldStoreTo(RouterInfo ri) {
        String v = ri.getVersion();
        if (VersionComparator.comp(v, MIN_STORE_VERSION) < 0) {return false;}
        RouterIdentity ident = ri.getIdentity();
        if (ident.getSigningPublicKey().getType() == SigType.DSA_SHA1) {return false;}
        EncType type = ident.getPublicKey().getType();
        if (DatabaseLookupMessage.USE_ECIES_FF) {return LeaseSetKeys.SET_BOTH.contains(type);}
        return type == EncType.ELGAMAL_2048;
    }

    /**
     * <p>Why {@link #shouldStoreTo} rejects a router, in the words a log line needs.
     * The predicate returns a bare boolean, which is enough to skip a peer but
     * leaves a reader looking at "old router" with no way to tell a peer that has
     * merely not upgraded from one still on DSA keys - different conditions with
     * different fixes. Reports every failing condition rather than the first, so
     * a peer that fails two gates is not misread as failing one.
     *
     * @param ri the router info to explain
     * @return the reasons as <code> * </code>-separated segments, or null when the
     *         router passes the gate and there is nothing to explain
     * @since 0.9.72+
     */
    static String storeRejectReason(RouterInfo ri) {
        if (shouldStoreTo(ri)) {return null;}
        List<String> reasons = new ArrayList<>(3);
        String v = ri.getVersion();
        if (VersionComparator.comp(v, MIN_STORE_VERSION) < 0) {
            reasons.add("Version " + v + " predates " + MIN_STORE_VERSION);
        }
        RouterIdentity ident = ri.getIdentity();
        if (ident.getSigningPublicKey().getType() == SigType.DSA_SHA1) {
            reasons.add("Signing key " + SigType.DSA_SHA1);
        }
        EncType type = ident.getPublicKey().getType();
        boolean encOk = DatabaseLookupMessage.USE_ECIES_FF
                            ? LeaseSetKeys.SET_BOTH.contains(type)
                            : type == EncType.ELGAMAL_2048;
        if (!encOk) {
            // A type the router does not know parses to a null EncType, and
            // "Encryption key null" reads as a bug in this line rather than a
            // peer running a cipher from before the type registry.
            reasons.add(type != null ? "Encryption key " + type : "Encryption key type not recognised");
        }
        return String.join(" * ", reasons);
    }

    /**
     * <p>Minimum version for LS2 stores.
     * @since 0.9.38
     */
    public static final String MIN_STORE_LS2_VERSION = "0.9.62";

    /**
     * <p>Is it new enough?
     *
     * @param ri the router info to check
     * @return true if the router supports LS2
     * @since 0.9.38
     */
    static boolean shouldStoreLS2To(RouterInfo ri) {
        String v = ri.getVersion();
        return VersionComparator.comp(v, MIN_STORE_LS2_VERSION) >= 0;
    }

    /**
     * <p>Was supported in 38, but they're now sigtype 11 which wasn't added until 39.
     * @since 0.9.39
     */
    public static final String MIN_STORE_ENCLS2_VERSION = "0.9.62";

    /**
     * <p>Is it new enough?
     *
     * @param ri the router info to check
     * @return true if the router supports encrypted LS2
     * @since 0.9.39
     */
    static boolean shouldStoreEncLS2To(RouterInfo ri) {
        String v = ri.getVersion();
        return VersionComparator.comp(v, MIN_STORE_ENCLS2_VERSION) >= 0;
    }

    /**
     * <p>Job to verify successful store delivery and trigger next steps.
     * <p>
     * Called after sending a dbStore to a peer successfully,
     * marking the store as successful.
     */
    private class SendSuccessJob extends JobImpl implements ReplyJob {
        /** <p>The peer we sent to. */
        private final RouterInfo _peer;
        /** <p>The tunnel used for sending (null for direct). */
        private final TunnelInfo _sendThrough;
        /** <p>Message size in bytes (rounded to 1KB). */
        private final int _msgSize;

        /**
         * <p>Create a success job for direct delivery.
         *
         * @param enclosingContext the router context
         * @param peer the peer the store message was sent to
         */
        public SendSuccessJob(RouterContext enclosingContext, RouterInfo peer) {
            this(enclosingContext, peer, null, 0);
        }

        /**
         * <p>Create a success job for tunnel delivery.
         *
         * @param enclosingContext the router context
         * @param peer the peer the store message was sent to
         * @param sendThrough the tunnel used for sending
         * @param size the message size
         */
        public SendSuccessJob(RouterContext enclosingContext, RouterInfo peer, TunnelInfo sendThrough, int size) {
            super(enclosingContext);
            _peer = peer;
            _sendThrough = sendThrough;
            if (size <= 0) {_msgSize = 0;}
            else {_msgSize = ((size + 1023) / 1024) * 1024;}
        }

        /**
         * <p>Name of this job.
         *
         * @return job name
         */
        public String getName() { return "Verify Kademlia Store Send"; }

        /**
         * <p>Handle the successful delivery acknowledgment.
         */
        public void runJob() {
            Hash hash = _peer.getIdentity().getHash();
            MessageWrapper.WrappedMessage wm = _state.getPendingMessage(hash);
            if (wm != null) {wm.acked();}
            long howLong = _state.confirmed(hash);

            if (_log.shouldInfo()) {
                _log.info("Store of key [" + _state.getTarget().toShortBase32() + "] to [" +
                          hash.toShortBase64() + "] succeeded -> Took " + howLong + "ms");
            }
            getContext().profileManager().dbStoreSent(hash, howLong);
            getContext().statManager().addRateData("netDb.ackTime", howLong, howLong);

            if ((_sendThrough != null) && (_msgSize > 0)) {
                if (_log.shouldDebug()) {
                    _log.debug("Sent a " + _msgSize + " byte NetDb message through: " + _sendThrough + " -> Took " + howLong + "ms");
                }
                for (int i = 0; i < _sendThrough.getLength(); i++) {
                    getContext().profileManager().tunnelDataPushed(_sendThrough.getPeer(i), howLong, _msgSize);
                }
                _sendThrough.incrementVerifiedBytesTransferred(_msgSize);
            }
            if (_sendThrough == null) {
                // advise comm system, to reduce lifetime of direct connections to floodfills
                getContext().commSystem().mayDisconnect(_peer.getHash());
            }

            if (_state.getCompleteCount() >= getRedundancy()) {succeed();}
            else {sendNext();}
        }

        /**
         * <p>Received message (unused, selector already verified match).
         *
         * @param message the received message (ignored)
         */
        public void setMessage(I2NPMessage message) {
            // intentionally empty - message already verified by selector match
        }
    }

    /**
     * <p>Job to handle failed store attempts.
     * <p>
     * Called when a particular peer failed to respond before the timeout was
     * reached, or if the peer could not be contacted at all.
     */
    private class FailedJob extends JobImpl {
        /** <p>The peer that failed to respond. */
        private final RouterInfo _peer;
        /** <p>When the message was sent. */
        private final long _sendOn;
        /** <p>Track if job has already run to prevent duplicate handling. */
        private final AtomicBoolean _wasRun = new AtomicBoolean();

        /**
         * <p>Create a failed job for a peer.
         *
         * @param enclosingContext the router context
         * @param peer the peer the store message was sent to
         * @param sendOn when the message was sent
         */
        public FailedJob(RouterContext enclosingContext, RouterInfo peer, long sendOn) {
            super(enclosingContext);
            _peer = peer;
            _sendOn = sendOn;
        }
        /**
         * <p>Handle the failed store attempt.
         */
        public void runJob() {
            if (!_wasRun.compareAndSet(false, true)) {return;}
            Hash hash = _peer.getIdentity().getHash();
            if (_log.shouldInfo()) {
                _log.info("Peer test of [" + hash.toShortBase64() + "] timed out sending key [" +
                          _state.getTarget().toShortBase64() + "]");
            }

            MessageWrapper.WrappedMessage wm = _state.getPendingMessage(hash);
            if (wm != null) {wm.fail();}
            _state.replyTimeout(hash);

            getContext().profileManager().dbStoreFailed(hash);
            getContext().statManager().addRateData("netDb.replyTimeout", getContext().clock().now() - _sendOn);

            sendNext();
        }
        /**
         * <p>Name of this failed job.
         *
         * @return job name
         */
        public String getName() {return "Timeout Kademlia Store Send";}
    }

    /**
     * <p>Handle successful completion of the store operation.
     * <p>
     * Called when the required redundancy level is reached.
     */
    protected void succeed() {
        if (_log.shouldDebug()) {_log.debug("State of successful send " + _state);}
        if (_onSuccess != null) {getContext().jobQueue().addJob(_onSuccess);}
        _state.complete(true);
        getContext().statManager().addRateData("netDb.storePeers", _state.getAttemptedCount());
    }

    /**
     * <p>Handle failed completion of the store operation.
     * <p>
     * Called when the store operation has exhausted all options.
     */
    protected void fail() {
        if (_log.shouldInfo()) {
            _log.info("Failed test sending key [" + _state.getTarget().toShortBase64() + "]" +
            " (Timeout: " + DataHelper.formatDuration(_timeoutMs) + ")" + (_log.shouldDebug() ? "\n* State of failed send: " + _state : ""));
        }
        if (_onFailure != null) {getContext().jobQueue().addJob(_onFailure);}
        _state.complete(true);
        getContext().statManager().addRateData("netDb.storeFailedPeers", _state.getAttemptedCount());
    }

}

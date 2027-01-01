package net.i2p.router.networkdb.kademlia;


import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.i2np.DatabaseSearchReplyMessage;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.JobImpl;
import net.i2p.router.ReplyJob;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.util.Log;

/**
 * <p>Called after a match to a db search is found
 * <p>
 * Used only by {@link SearchJob} which is only {@link ExploreJob}ploreJob.
 */
class SearchUpdateReplyFoundJob extends JobImpl implements ReplyJob {
    /** <p>The log for the search update. */
    private final Log _log;
    /** <p>The reply message that was found. */
    private I2NPMessage _message;
    /** <p>The hash of the searched peer. */
    private final Hash _peer;
    /** <p>The state of the search. */
    private final SearchState _state;
    /** <p>The network database facade. */
    private final KademliaNetworkDatabaseFacade _facade;
    /** <p>The search job being updated. */
    private final SearchJob _job;
    /** <p>The tunnel the request was sent through. */
    private final TunnelInfo _outTunnel;
    /** <p>The tunnel the reply came back through. */
    private final TunnelInfo _replyTunnel;
    /** <p>True if the peer is a floodfill. */
    private final boolean _isFloodfillPeer;
    /** <p>When the request was sent. */
    private final long _sentOn;

    /**
     * <p>Create job with no tunnel info.
     *
     * @param context the router context supplying the log and the network
     * database facade
     * @param peer the peer that returned the matching database reply
     * @param state the search this job continues
     * @param facade the network database facade to store the found entry in
     * @param job the search job to tell when the reply has been handled
     */
    public SearchUpdateReplyFoundJob(RouterContext context, RouterInfo peer,
                                     SearchState state, KademliaNetworkDatabaseFacade facade,
                                     SearchJob job) {
        this(context, peer, state, facade, job, null, null);
    }

    /**
     * <p>Create job with tunnel info for reply routing.
     *
     * @param context the router context supplying the log and the network
     * database facade
     * @param peer the peer that returned the matching database reply
     * @param state the search this job continues
     * @param facade the network database facade to store the found entry in
     * @param job the search job to tell when the reply has been handled
     * @param outTunnel the tunnel the original search request went out on, used
     * to reply over the same path
     * @param replyTunnel the tunnel to send the reply back over, or null to let
     * the job build one from the peer's RouterInfo
     */
    public SearchUpdateReplyFoundJob(RouterContext context, RouterInfo peer,
                                     SearchState state, KademliaNetworkDatabaseFacade facade,
                                     SearchJob job, TunnelInfo outTunnel, TunnelInfo replyTunnel) {
        super(context);
        _log = context.logManager().getLog(SearchUpdateReplyFoundJob.class);
        _peer = peer.getIdentity().getHash();
        _isFloodfillPeer = FloodfillNetworkDatabaseFacade.isFloodfill(peer);
        _state = state;
        _facade = facade;
        _job = job;
        _outTunnel = outTunnel;
        _replyTunnel = replyTunnel;
        _sentOn = System.currentTimeMillis();
    }

    /**
     * <p>Name of this job.
     *
     * @return the fixed label "Update Kademlia Search Reply Found " (note the
     *         trailing space), used to identify this job in logs and statistics
     */
    @Override
    public String getName() { return "Update Kademlia Search Reply Found "; }

    /**
     * <p>Process the store message and continue the search.
     */
    public void runJob() {
        if (_isFloodfillPeer)
            _job.decrementOutstandingFloodfillSearches();

        I2NPMessage message = _message;
        if (_log.shouldInfo())
            _log.info("Reply from [" + _peer.toShortBase64()
                      + "] with " + message.getClass().getSimpleName().replace("Database", "Db").replace("Message", "Msg"));

        long howLong = System.currentTimeMillis() - _sentOn;
        // assume requests are 1KB (they're almost always much smaller, but tunnels have a fixed size)
        int msgSize = 1024;

        if (_replyTunnel != null) {
            for (int i = 0; i < _replyTunnel.getLength(); i++)
                getContext().profileManager().tunnelDataPushed(_replyTunnel.getPeer(i), howLong, msgSize);
            _replyTunnel.incrementVerifiedBytesTransferred(msgSize);
        }
        if (_outTunnel != null) {
            for (int i = 0; i < _outTunnel.getLength(); i++)
                getContext().profileManager().tunnelDataPushed(_outTunnel.getPeer(i), howLong, msgSize);
            _outTunnel.incrementVerifiedBytesTransferred(msgSize);
        }

        int type = message.getType();
        if (type == DatabaseStoreMessage.MESSAGE_TYPE) {
            long timeToReply = _state.dataFound(_peer);
            DatabaseStoreMessage msg = (DatabaseStoreMessage)message;
            DatabaseEntry entry = msg.getEntry();
            getContext().profileManager().dbLookupSuccessful(_peer, timeToReply);
            try {
                if (entry.isLeaseSet()) {
                    LeaseSet ls = (LeaseSet) entry;
                    if (_state.shouldStoreInitial()) {
                        LeaseSet best = _state.getBestInitialLeaseSet();
                        if (best != null) {
                            _state.setStoredLeaseDate(best.getLatestLeaseDate());
                            _facade.store(ls.getHash(), best);
                            if (_log.shouldInfo()) {
                                _log.info("Stored best initial LeaseSet from [" + _peer.toShortBase64() +
                                          "] -> Newest lease: " +
                                          SearchState.leaseAge(best.getLatestLeaseDate(),
                                                               getContext().clock().now()));
                            }
                        }
                        _state.clearInitialTracking();
                    } else {
                        _state.addInitialLeaseSetResponse(_peer, ls);
                    }
                } else {
                    RouterInfo ri = (RouterInfo) entry;
                    _facade.store(ri.getHash(), ri);
                }
            } catch (UnsupportedCryptoException iae) {
                // don't blame the peer
                getContext().profileManager().dbLookupSuccessful(_peer, timeToReply);
                _state.abort();
                // searchNext() will call fail()
            } catch (IllegalArgumentException iae) {
                if (_log.shouldDebug()) {
                    if (KademliaNetworkDatabaseFacade.isStaleRouterInfo(iae.getMessage())) {
                        _log.debug("Stale RouterInfo from [" + _peer.toShortBase64() +
                                   "] -> " + DataHelper.messageOf(iae));
                    } else {
                        _log.debug("Invalid data packet from [" + _peer.toShortBase64() +
                                   "] -> " + DataHelper.messageOf(iae));
                        // blame the peer
                        getContext().profileManager().dbLookupReply(_peer, 0, 0, 1, 0, timeToReply);
                    }
                }
            }
        } else if (type == DatabaseSearchReplyMessage.MESSAGE_TYPE) {
            _job.replyFound((DatabaseSearchReplyMessage)message, _peer);
        } else {
            if (_log.shouldError())
                _log.error("Reply job matched an unexpected message type -> Ignoring it" +
                           " * Type: " + message.getClass().getSimpleName() +
                           " * MsgID: " + message.getUniqueId());
            return;
        }

        _job.searchNext();
    }

    /**
     * <p>Store the matched message, then continue the search.
     */
    @Override
    public void setMessage(I2NPMessage message) { _message = message; }
}

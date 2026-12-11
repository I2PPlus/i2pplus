package net.i2p.router.networkdb.kademlia;

import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.i2np.DatabaseLookupMessage;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelInfo;
import net.i2p.router.util.PeerLogFormatter;

/**
 * <p>Performs a targeted lookup to a single peer for a specific key.
 * <p>
 * This specialized search job queries exactly one peer for a RouterInfo
 * associated with the target key. Despite extending FloodOnlySearchJob,
 * this is not a flood operation but rather a direct, point-to-point lookup
 * designed for specific scenarios where the target peer is known.
 * <p>
 * Used primarily for followup operations and targeted peer validation
 * where the response from a specific peer is required. The job handles
 * tunnel selection, message construction, and timeout management for
 * reliable single-peer communication.
 */
class SingleSearchJob extends FloodOnlySearchJob {
    /** <p>The hash being looked up. */
    private final Hash _to;
    /** <p>The lookup message awaiting a reply. */
    private OutNetMessage _onm;

    /** <p>How long to wait for the reply - 8 seconds. */
    private static final int TIMEOUT = 8*1000;

    /**
     * <p>Send one DatabaseLookupMessage straight to a chosen peer over
     * exploratory tunnels, instead of flooding the networkDb with it.
     *
     * @param ctx the router context for the parent search job
     * @param key for Router Info ONLY
     * @param to the peer the lookup is sent to
     */
    public SingleSearchJob(RouterContext ctx, Hash key, Hash to) {
        // warning, null FloodfillNetworkDatabaseFacade ...
        // define our own failed() and success() below so _facade isn't used.
        super(ctx, null, key, null, null, TIMEOUT, false);
        _to = to;
    }

    @Override
    public String getName() { return "Start DbStoreReplyMsg Search for NetDb key"; }

    @Override
    public boolean shouldProcessDSRM() { return false; } // don't loop

    @Override
    public void runJob() {
        _onm = getContext().messageRegistry().registerPending(_replySelector, _onReply, _onTimeout);
        DatabaseLookupMessage dlm = new DatabaseLookupMessage(getContext(), true);
        TunnelInfo replyTunnel = getContext().tunnelManager().selectInboundExploratoryTunnel(_to);
        TunnelInfo outTunnel = getContext().tunnelManager().selectOutboundExploratoryTunnel(_to);
        if ( (replyTunnel == null) || (outTunnel == null) ) {
            if (_log.shouldInfo()) {
                String peerTag = PeerLogFormatter.routerHashTag(_to, getContext().routerHash());
                _log.info(notSentLine(keyTag(), peerTag));
            }
            failed();
            return;
        }
        dlm.setFrom(replyTunnel.getPeer(0));
        dlm.setMessageExpiration(getContext().clock().now()+5*1000);
        dlm.setReplyTunnel(replyTunnel.getReceiveTunnelId(0));
        dlm.setSearchKey(_key);
        dlm.setSearchType(DatabaseLookupMessage.Type.RI);

        if (_log.shouldInfo()) {
            String peerTag = PeerLogFormatter.routerHashTag(_to, getContext().routerHash());
            _log.info(lookupSentLine(keyTag(), peerTag, TIMEOUT));
        }
        getContext().tunnelDispatcher().dispatchOutbound(dlm, outTunnel.getSendTunnelId(0), _to);
        _lookupsRemaining.set(1);
    }

    @Override
    void failed() {
        getContext().messageRegistry().unregisterPending(_onm);
        getContext().profileManager().dbLookupFailed(_to);
    }

    @Override
    void success() {
        getContext().profileManager().dbLookupSuccessful(_to, System.currentTimeMillis()-_created);
    }

    /**
     * <p>The record for a lookup that went out: which key, which peer, and how long
     * we will wait for the answer.
     * <p>
     * The line written before this one was "SingleSearch for [x] sent to [y]" -
     * the job's own class name as the verb, and the RouterInfo key in the eight
     * character Base 32 form the console log viewer reads as a lease set, so the
     * record linked to the wrong kind of entry.
     *
     * @param keyTag the key being looked up, from {@link FloodSearchJob#keyTag()}
     * @param peerTag the peer we asked, from
     *                {@link net.i2p.router.util.PeerLogFormatter#routerHashTag}
     * @param timeoutMs how long the search waits before it fails, in ms
     * @return the line to log, never null
     * @since 0.9.72+
     */
    static String lookupSentLine(String keyTag, String peerTag, long timeoutMs) {
        return "NetDb lookup for " + keyTag + " sent to " + peerTag +
               " -> Awaiting the reply for " + DataHelper.formatDuration(timeoutMs);
    }

    /**
     * <p>The record for a lookup that never went out because we have no exploratory
     * tunnels to that peer. Nothing else in the log says the lookup was attempted
     * and dropped, so without this line the failure is silent.
     *
     * @param keyTag the key we wanted to look up, from {@link FloodSearchJob#keyTag()}
     * @param peerTag the peer we would have asked, from
     *                {@link net.i2p.router.util.PeerLogFormatter#routerHashTag}
     * @return the line to log, never null
     * @since 0.9.72+
     */
    static String notSentLine(String keyTag, String peerTag) {
        return "NetDb lookup for " + keyTag + " not sent -> No exploratory tunnels to " + peerTag;
    }
}

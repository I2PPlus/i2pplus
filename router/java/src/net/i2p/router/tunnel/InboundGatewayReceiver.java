package net.i2p.router.tunnel;

import net.i2p.data.Hash;
import net.i2p.data.i2np.TunnelDataMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.JobImpl;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;

/**
 * <p>Handle messages at the IBGW.
 * Not used for zero-hop IBGWs.
 */
class InboundGatewayReceiver implements TunnelGateway.Receiver {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>The hop config of this gateway. */
    private final HopConfig _config;
    /** <p>The router info of the next hop. */
    private RouterInfo _target;

    /** <p>Most time spent looking up the target. */
    private static final long MAX_LOOKUP_TIME = 15*1000L;
    /** <p>The priority of the participating messages. */
    private static final int PRIORITY = OutNetMessage.PRIORITY_PARTICIPATING;

    /**
     * <p>Binds the router context and hop configuration.
     *
     * @param ctx the router context
     * @param cfg the hop configuration
     */
    public InboundGatewayReceiver(RouterContext ctx, HopConfig cfg) {
        _context = ctx;
        _config = cfg;
        // all createRateStat() in TunnelDispatcher
    }

    /**
     * <p>Queue the encrypted data for delivery to the next hop.
     *
     * @param encrypted the I2P message received on the inbound tunnel
     * @return the message unique ID
     */
    public long receiveEncrypted(byte[] encrypted) {
        return receiveEncrypted(encrypted, false);
    }

    /**
     * <p>Queue the encrypted data for delivery, with the netDb lookup already done.
     *
     * @param encrypted the I2P message received on the inbound tunnel
     * @param alreadySearched true if the caller has already looked the next hop up in
     *                        the network database, so no further lookup and stat
     *                        accounting is needed here
     * @return the message unique ID, or -1 if the next hop's RouterInfo is not yet
     *         known and an asynchronous lookup was started instead
     */
    public long receiveEncrypted(byte[] encrypted, boolean alreadySearched) {
        if (!alreadySearched)
            _config.incrementProcessedMessages();
        if (_target == null) {
            _target = _context.netDb().lookupRouterInfoLocally(_config.getSendTo());
            if (_target == null) {
                // It should be rare to forget the router info for the next peer
                ReceiveJob j = null;
                if (alreadySearched)
                    _context.statManager().addRateData("tunnel.inboundLookupSuccess", 0);
                else
                    j = new ReceiveJob(_context, encrypted);
                _context.netDb().lookupRouterInfo(_config.getSendTo(), j, j, MAX_LOOKUP_TIME);
                return -1;
            }
        }
        if (alreadySearched)
            _context.statManager().addRateData("tunnel.inboundLookupSuccess", 1);

        // We do this before the preprocessor now (i.e. before fragmentation)
        TunnelDataMessage msg = new TunnelDataMessage(_context);
        msg.setData(encrypted);
        msg.setTunnelId(_config.getSendTunnel());

        OutNetMessage out = new OutNetMessage(_context, msg, msg.getMessageExpiration(), PRIORITY, _target);
        _context.outNetMessagePool().add(out);
        // The block leaving us for the next hop is this hop's outbound traffic -
        // the inbound half is counted where the gateway message arrives, in
        // ThrottledPumpedTunnelGateway. Counted at the hand-off to the send queue
        // rather than at the entry of this method because a deferred message comes
        // back through ReceiveJob with the same bytes, and the message size is the
        // figure the transport charges for the send, so the two totals are made of
        // the same bytes.
        _config.incrementProcessedBytes(msg.getMessageSize(), false);
        return msg.getUniqueId();
    }

    /**
     * <p>The next hop.
     * @return non-null
     * @since 0.9.3
     */
    @Override
    public Hash getSendTo() {
        return _config.getSendTo();
    }

    /** <p>Job receiving one message for the next hop. */
    private class ReceiveJob extends JobImpl {
        /** <p>The encrypted message data. */
        private final byte[] _encrypted;

        /**
         * <p>Holds the encrypted gateway message so it can be handed to the
         * receiver once the job queue reaches it.
         *
         * @param ctx the router context
         * @param data the encrypted gateway message
         */
        public ReceiveJob(RouterContext ctx, byte[] data) {
            super(ctx);
            _encrypted = data;
        }

        /**
         * <p>The name of this job.
         *
         * @return the name this job is listed under in the job queue and the logs,
         *         "Lookup IBGW First Hop"
         */
        public String getName() { return "Lookup IBGW First Hop"; }

        /**
         * <p>Continue the router info lookup for the next hop.
         */
        public void runJob() {
            receiveEncrypted(_encrypted, true);
        }
    }
}

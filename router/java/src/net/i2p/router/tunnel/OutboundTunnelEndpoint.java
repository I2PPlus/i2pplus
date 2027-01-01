package net.i2p.router.tunnel;

import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.I2NPMessageException;
import net.i2p.data.i2np.TunnelDataMessage;
import net.i2p.data.i2np.UnknownI2NPMessage;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.util.PeerLogFormatter;
import net.i2p.util.Log;
import net.i2p.util.SyntheticREDQueue;

/**
 * <p>We are the end of an outbound tunnel that we did not create.
 * Gather fragments and honor the instructions as received.
 */
class OutboundTunnelEndpoint {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for the outbound tunnel endpoint. */
    private final Log _log;
    /** <p>The hop configuration of our tunnel. */
    private final HopConfig _config;
    /** <p>Processes the messages for the previous hop. */
    private final HopProcessor _processor;
    /** <p>Reassembles the fragmented lease sets. */
    private final FragmentHandler _handler;
    /** <p>Distributes the messages we relay onward. */
    private final OutboundMessageDistributor _outDistributor;
    /** <p>Queue estimating the outbound share used while relaying. */
    private final SyntheticREDQueue _partBWE;
    /** <p>Lease set store messages relayed. */
    private int _lsdsm;
    /** <p>Router info store messages relayed. */
    private int _ridsm;
    /** <p>Other messages relayed. */
    private int _i2npmsg;
    /** <p>Total messages relayed. */
    private int _totalmsg;

    /**
     * <p>Binds the context, config, and processor, sizing the RED queue to the allocated bandwidth.
     *
     * @param ctx the router context
     * @param config the hop configuration, whose allocated bandwidth sizes the RED queue and
     *               may be raised to the per-tunnel maximum when it is still at its estimate
     * @param processor the inbound hop processor, used to decrypt each message before handling
     */
    public OutboundTunnelEndpoint(RouterContext ctx, HopConfig config, HopProcessor processor) {
        _context = ctx;
        _log = ctx.logManager().getLog(OutboundTunnelEndpoint.class);
        _config = config;
        _processor = processor;
        _handler = new FragmentHandler(ctx, new DefragmentedHandler(), false);
        int oldAllocated = _config.getAllocatedBW();
        int allocated = oldAllocated;
        int shareBps = 1000 * TunnelDispatcher.getShareBandwidth(_context);
        int reasonableMax = shareBps / 2;
        if (oldAllocated <= TunnelParticipant.DEFAULT_BW_PER_TUNNEL_ESTIMATE ||
            oldAllocated < reasonableMax / 10) {
            allocated = _context.tunnelDispatcher().getMaxPerTunnelBandwidth(TunnelDispatcher.Location.OBEP);
            _config.setAllocatedBW(allocated);
        }
        int effectiveBw = allocated;
        // Dynamic RED thresholds scaled to bandwidth - handle bursts without drops
        int minThreshold = Math.max(2048, effectiveBw / 4);
        int maxThreshold = Math.max(8192, effectiveBw);
        _partBWE = new SyntheticREDQueue(_context, effectiveBw, minThreshold, maxThreshold);
        _outDistributor = new OutboundMessageDistributor(ctx, OutNetMessage.PRIORITY_PARTICIPATING, _partBWE);
        _totalmsg = _lsdsm = _ridsm = _i2npmsg = 0;
    }

    /**
     * <p>Decrypt and honor the instructions of an incoming tunnel data message.
     * @param msg the tunnel data message, already registered with the message registry
     * @param recvFrom the hash to blame for a decryption failure, the previous hop
     */
    public void dispatch(TunnelDataMessage msg, Hash recvFrom) {
        _config.incrementProcessedMessages();
        _config.incrementProcessedBytes(msg.getMessageSize(), true);
        byte[] data = msg.getData();
        boolean ok = _processor.process(data, 0, data.length, recvFrom);
        if (!ok) {
            // invalid IV
            // If we pass it on to the handler, it will fail
            // If we don't, the data buf won't get released from the cache... that's ok
            if (_log.shouldInfo())
                _log.info("Invalid IV -> Dropping message at outbound endpoint " + _config.toShortString());
            return;
        }
        ok = _handler.receiveTunnelMessage(data, 0, data.length);
        if (!ok) {
            // blame previous hop
            Hash h = _config.getReceiveFrom();
            if (h != null) {
                if (_log.shouldWarn())
                    _log.warn(Log.packRow(toString() + " -> Blaming the previous hop for the failed tunnel",
                                          "Penalty: 50%",
                                          "Peer: [" + h.toShortBase64() + ']'));
                _context.profileManager().tunnelFailed(h, 50);
            }
        }
    }

    /** <p>Handler for the reassembled lease sets. */
    private class DefragmentedHandler implements FragmentHandler.DefragmentedReceiver {

        /** <p>Handles a message reassembled from fragments. */
        private DefragmentedHandler() {}

        /**
         * <p>Warning - as of 0.9.63, msg will be an UnknownI2NPMessage,
         * and must be converted before handling locally.
         */
        @Override
        public void receiveComplete(I2NPMessage msg, Hash toRouter, TunnelId toTunnel) {
            _totalmsg++;
            if (toRouter == null) {
                // Delivery type LOCAL is not supported at the OBEP
                // We don't have any use for it yet.
                // Don't send to OutboundMessageDistributor.distribute() which will NPE or fail
                if (_log.shouldWarn())
                    _log.warn("Dropping messsage at Outbound Endpoint -> Unsupported delivery instruction type (LOCAL)");
                return;
            }

            int type = msg.getType();
            if (type == DatabaseStoreMessage.MESSAGE_TYPE) {
                // If UnknownI2NPMessage, convert it.
                // See FragmentHandler.receiveComplete()
                if (msg instanceof UnknownI2NPMessage) {
                    try {
                        UnknownI2NPMessage umsg = (UnknownI2NPMessage) msg;
                        msg = umsg.convert();
                    } catch (I2NPMessageException ime) {
                        if (_log.shouldInfo())
                            _log.info("Unable to convert to standard message class at zero-hop Inbound Gateway \n* " + DataHelper.messageOf(ime));
                        return;
                    }
                }
                DatabaseStoreMessage dsm = (DatabaseStoreMessage) msg;
                DatabaseEntry entry = dsm.getEntry();
                if (entry.getType() == DatabaseEntry.KEY_TYPE_ROUTERINFO) {
                    long now = _context.clock().now();
                    long date = entry.getDate();
                    if (date < now - 60*60*1000L) {
                        if (_log.shouldWarn()) {
                            _log.warn("Dropping " + (toTunnel == null ? "DIRECT" : "") +
                                      " DbStoreMsg of stale RouterInfo [" + dsm.getKey().toShortBase64() +
                                      "] at Outbound Endpoint to Router [" + toRouter.toShortBase64() + "]");
                        }
                        return;
                    } else if (date > now + 2*60*1000L) {
                        if (_log.shouldWarn()) {
                            _log.warn("Dropping " + (toTunnel == null ? "DIRECT" : "") +
                                      " DbStoreMsg of future RouterInfo [" + dsm.getKey().toShortBase64() +
                                      "] at Outbound Endpoint to Router [" + toRouter.toShortBase64() + "]");
                        }
                        return;
                    }
                }
            }

            if (_log.shouldDebug()) {
                _log.debug(forwardLine(_config.toShortString(), toRouter, toTunnel, msg));
            }
            if (toTunnel == null) {
                int msgtype = msg.getType();
                if (msgtype == DatabaseStoreMessage.MESSAGE_TYPE) {
                    DatabaseStoreMessage dsm = (DatabaseStoreMessage)msg;
                    if (!dsm.getEntry().isLeaseSet()) {
                        _ridsm++;
                        _context.statManager().addRateData("tunnel.outboundTunnelEndpointFwdRIDSM", 1);
                        if (_log.shouldLog(Log.INFO))
                            _log.infoThrottled("obep-forward-ridsm",
                                               "Outbound endpoint forwarded a RouterInfo DatabaseStore message -> To " +
                                               PeerLogFormatter.routerHashTag(toRouter, _context.routerHash()) +
                                               "\n* From tunnel: " + _config.getReceiveTunnelId() +
                                               " * MsgID: " + msg.getUniqueId());
                    } else {
                        _lsdsm++;
                        if (_log.shouldLog(Log.INFO))
                            _log.infoThrottled("obep-forward-lsdsm",
                                               "Outbound endpoint forwarded a LeaseSet DatabaseStore message -> To " +
                                               PeerLogFormatter.routerHashTag(toRouter, _context.routerHash()) +
                                               "\n* From tunnel: " + _config.getReceiveTunnelId() +
                                               " * MsgID: " + msg.getUniqueId());
                    }
                } else {
                    _i2npmsg++;
                    if (_log.shouldLog(Log.INFO))
                        _log.infoThrottled("obep-forward-i2np",
                                           "Outbound endpoint forwarded an I2NP message -> To " +
                                           PeerLogFormatter.routerHashTag(toRouter, _context.routerHash()) +
                                           "\n* Type: " + typeName(msg) + " * From tunnel: " +
                                           _config.getReceiveTunnelId() + " * MsgID: " + msg.getUniqueId());
                }
            }
            int size = msg.getMessageSize();
            // don't drop it if we are the target
            boolean toUs = _context.routerHash().equals(toRouter);
            if (!toUs) {
                if (_context.tunnelDispatcher().shouldDropParticipatingMessage(TunnelDispatcher.Location.OBEP, type, size, _partBWE)) {
                    return;
                }
            }
            // this overstates the stat somewhat, but ok for now
            _outDistributor.distribute(msg, toRouter, toTunnel);
        }
    }

    /**
     * <p>The line for a full message that arrived down this outbound tunnel and is
     * being handed on: the tunnel it came in on, who it is going to, and what
     * it is.
     * <p>
     * The tunnel id used to be glued straight onto the bracketed router hash -
     * {@code Forwarding to [3ddrsE]:123456789} - so the console linkifier saw a
     * nine-character token that is neither a router hash nor a lease set, and
     * the id was dead text. It is its own value now.
     * <p>
     * This is a per-message trace, not an event: 3,580 records in an 18-minute
     * ring on a router whose tunnels were healthy. The aggregate for the same
     * path is the required stat {@code tunnel.participatingMessageCount}, and
     * the interesting cases - a RouterInfo or LeaseSet store, or any other I2NP
     * message forwarded to a peer - are reported throttled at info beside it, so
     * the line goes to debug.
     *
     * @param tunnel this tunnel, in its short description form
     * @param toRouter the peer the message is being forwarded to
     * @param toTunnel the tunnel it is going out on, null to send it directly
     * @param msg the message being forwarded
     * @return the line to log
     * @since 0.9.72+
     */
    static String forwardLine(String tunnel, Hash toRouter, TunnelId toTunnel, I2NPMessage msg) {
        String line = "Full message received from outbound tunnel " + tunnel +
                      " -> Forwarding to [" + toRouter.toShortBase64() + "]";
        if (toTunnel != null) {
            line += " * Tunnel: " + toTunnel.getTunnelId();
        }
        return line + "\n* Type: " + typeName(msg) + " * MsgID: " + msg.getUniqueId();
    }

    /**
     * <p>The message type in words, with its number beside it for grepping. A bare
     * "Type: 4" is not a finding - only the spec says whether 4 is a lookup or a
     * store, and the reader at 3am does not have the spec open.
     *
     * @param msg the message to name
     * @return the type name and number, never the number alone
     * @since 0.9.72+
     */
    static String typeName(I2NPMessage msg) {
        return msg.getClass().getSimpleName() + " (" + msg.getType() + ")";
    }

    /**
     * <p>This router's role in the tunnel plus the id it is registered under, for a
     * log line. Unbracketed and in words: the old form wrapped a ten-digit tunnel
     * id in square brackets, the one form the console log viewer parses as a
     * hash, and named the role as one camel-cased word.
     *
     * @param tunnelId the id the endpoint is registered under
     * @return the label, never null
     * @since 0.9.72+
     */
    static String endpointLabel(long tunnelId) {
        return "Outbound Endpoint Tunnel: " + tunnelId;
    }

    /**
     * <p>Tunnel summary for log messages.
     *
     * @since 0.9.8
     */
    @Override
    public String toString() {
        return endpointLabel(_config.getReceiveTunnelId());
    }
}

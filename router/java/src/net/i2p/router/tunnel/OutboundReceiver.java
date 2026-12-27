package net.i2p.router.tunnel;

import net.i2p.data.Hash;
import net.i2p.data.i2np.TunnelDataMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.JobImpl;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>We are the outbound gateway - we created this outbound tunnel.
 * Receive the outbound message after it has been preprocessed and encrypted,
 * then forward it on to the first hop in the tunnel.
 * <p>
 * Not used for zero-hop OBGWs.
 */
class OutboundReceiver implements TunnelGateway.Receiver {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for the outbound receiver. */
    private final Log _log;
    /** <p>The tunnel the messages go through. */
    private final TunnelCreatorConfig _config;
    /** <p>The cached next hop router info. */
    private RouterInfo _nextHopCache;
    /** <p>Send priority of the tunnel messages. */
    private final int _priority;
    /** <p>The same job instance run after any failed send. */
    private final JobImpl _sendFailJob;

    /** <p>Time allowed for the next hop lookup. */
    private static final long MAX_LOOKUP_TIME = 15*1000L;
    /** <p>Send priority of our own tunnel messages. */
    private static final int PRIORITY = OutNetMessage.PRIORITY_MY_DATA;

    /**
     * <p>Binds the context and tunnel config, caching the first hop router info.
     *
     * @param ctx router context, used for the log, the netdb lookup and the failure job
     * @param cfg tunnel configuration supplying the first hop, priority and send tunnel
     */
    public OutboundReceiver(RouterContext ctx, TunnelCreatorConfig cfg) {
        _context = ctx;
        _log = ctx.logManager().getLog(OutboundReceiver.class);
        _config = cfg;
        _nextHopCache = _context.netDb().lookupRouterInfoLocally(_config.getPeer(1));
        _priority = PRIORITY + cfg.getPriority();
        _sendFailJob = new SendFailedJob(ctx);
        // all createRateStat() in TunnelDispatcher
    }

    /**
     * <p>Forward the encrypted data to the first hop in the tunnel.
     */
    public long receiveEncrypted(byte[] encrypted) {
        TunnelDataMessage msg = new TunnelDataMessage(_context);
        msg.setData(encrypted);
        msg.setTunnelId(_config.getConfig(0).getSendTunnel());

        if (_log.shouldDebug())
            _log.debug("Received encrypted message, sending out via " + _config + ": " + msg);
        RouterInfo ri = _nextHopCache;
        if (ri == null) {
            ri = _context.netDb().lookupRouterInfoLocally(_config.getPeer(1));
            _nextHopCache = ri;
        }
        if (ri != null) {
            send(msg, ri);
            return msg.getUniqueId();
        } else {
            // It should be rare to forget the router info for a peer in our own tunnel.
            if (_log.shouldInfo())
                _log.info("Lookup of [" + _config.getPeer(1).toShortBase64() + "] required for " + msg);
            _context.netDb().lookupRouterInfo(_config.getPeer(1), new SendJob(_context, msg),
                                              new LookupFailedJob(_context), MAX_LOOKUP_TIME);
            return -1;
        }
    }

    /**
     * <p>The next hop.
     * @return non-null
     * @since 0.9.3
     */
    public Hash getSendTo() {
        return _config.getPeer(1);
    }

    /**
     * <p>Queues the message for sending to the next hop.
     *
     * @param msg the message to send
     * @param ri the next hop's router info
     */
    private void send(TunnelDataMessage msg, RouterInfo ri) {
        if (_log.shouldDebug())
            _log.debug("Forwarding encrypted message via " + _config + " (MsgID " + msg.getUniqueId() + ")");
        OutNetMessage m = new OutNetMessage(_context, msg, msg.getMessageExpiration(), _priority, ri);
        // set a job to fail the tunnel if we can't send the message
        m.setOnFailedSendJob(_sendFailJob);
        _context.outNetMessagePool().add(m);
        _config.incrementProcessedMessages();
        // The block leaving us for the next hop is the outbound traffic of a tunnel
        // we created: nothing else on this path counts it, which is why the tunnels
        // page reported 0 bytes out for tunnels that had carried payload.
        _config.incrementProcessedBytes(msg.getMessageSize(), false);
    }

    /** <p>Job sending one message to the next hop. */
    private class SendJob extends JobImpl {
        /** <p>The message to send. */
        private final TunnelDataMessage _msg;

        /**
         * <p>Builds the send job for one tunnel data message.
         *
         * @param ctx the router context
         * @param msg the message to send once the first hop is found
         */
        public SendJob(RouterContext ctx, TunnelDataMessage msg) {
            super(ctx);
            _msg = msg;
        }

        /**
         * <p>The name of this job.
         *
         * @return the job name {@code Send to OBGW after Lookup}, which the job
         *         queue uses to key this job's statistics
         */
        public String getName() { return "Send to OBGW after Lookup"; }

        /**
         * <p>Send the queued message once the first hop is found.
         */
        public void runJob() {
            RouterInfo ri = _context.netDb().lookupRouterInfoLocally(_config.getPeer(1));
            if (_log.shouldDebug()) {
                _log.debug("Looking up the first hop of an outbound tunnel -> " +
                           (ri != null ? "Router found" : "Router not found") +
                           " * Router: [" + _config.getPeer(1).toShortBase64() + "]");
            }
            int stat;
            if (ri != null) {
                _nextHopCache = ri;
                send(_msg, ri);
                stat = 1;
            } else {
                stat = 0;
            }
            _context.statManager().addRateData("tunnel.outboundLookupSuccess", stat);
        }
    }

    /**
     * <p>Immediately fail the tunnel if the lookup fails.
     * This should be very rare, we should always have the RI locally.
     */
    private class LookupFailedJob extends JobImpl {
        /**
         * <p>Binds the router context.
         *
         * @param ctx the router context
         */
        public LookupFailedJob(RouterContext ctx) {
            super(ctx);
        }

        /**
         * <p>The name of this job.
         *
         * @return the job name {@code Timeout OBGW Lookup}, which the job queue
         *         uses to key this job's statistics
         */
        public String getName() { return "Timeout OBGW Lookup"; }

        /**
         * <p>Fail the tunnel since the first hop lookup timed out.
         */
        public void runJob() {
            if (_log.shouldInfo())
                _log.info("Lookup of [" + _config.getPeer(1).toShortBase64() + "] failed for " + _config.toShortString());
            _context.statManager().addRateData("tunnel.outboundLookupSuccess", 0);
            _config.tunnelFailedFirstHop();
        }
    }

    /**
     * <p>Immediately fail the tunnel if the send fails.
     *
     * @since 0.9.53
     */
    private class SendFailedJob extends JobImpl {
        /**
         * <p>Binds the router context.
         *
         * @param ctx the router context
         */
        public SendFailedJob(RouterContext ctx) {
            super(ctx);
        }

        /**
         * <p>The name of this job.
         *
         * @return the job name {@code OBGW Send Failure}, which the job queue
         *         uses to key this job's statistics
         */
        public String getName() { return "OBGW Send Failure"; }

        /**
         * <p>Record a failed send to the first hop and fail the tunnel only once
         * the failure is not just a burst.
         * <p>
         * The job is shared by every message on this tunnel and is only
         * deduped while queued, so one congested second runs it many times.
         * TunnelCreatorConfig collapses the burst, spaces the failures out,
         * and latches the escalation, so a transient stall costs one log
         * line and a dead first hop still fails the tunnel promptly.
         */
        public void runJob() {
            int streak = _config.recordFirstHopSendFailure();
            if (streak <= 0) {return;}
            _context.statManager().addRateData("tunnel.firstHopSendFailure", streak);
            _config.firstHopSendFailureStreak(streak);
            if (_log.shouldDebug()) {
                _log.debug("Send to [" + _config.getPeer(1).toShortBase64() +
                           "] failed " + streak + "/" +
                           TunnelCreatorConfig.FIRST_HOP_FAILURE_THRESHOLD +
                           " times for " + _config.toShortString());
            }
            if (streak >= TunnelCreatorConfig.FIRST_HOP_FAILURE_THRESHOLD) {
                _config.tunnelFailedFirstHop();
            }
        }
    }
}

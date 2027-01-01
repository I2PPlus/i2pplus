package net.i2p.router.tunnel;

import java.util.Locale;
import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.TunnelDataMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.JobImpl;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterThrottleImpl;
import net.i2p.util.Log;
import net.i2p.util.SyntheticREDQueue;

/**
 * <p>Participates in a tunnel at an intermediate hop (not gateway or endpoint).
 * Handles message dispatching, bandwidth throttling, fragment reassembly,
 * and next-hop routing.
 * <p>
 * Optimized for hosting many tunnels efficiently.
 */
class TunnelParticipant {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for the tunnel participant. */
    private final Log _log;
    /** <p>The hop configuration of our tunnel. */
    private final HopConfig _config;
    /** <p>Processes the messages for the next hop. */
    private final HopProcessor _processor;

    /**
     * <p>Format a bandwidth value in B/s to a human-readable string, for the
     * allocation lines this class logs at init and on every re-allocation. The
     * decimal separator is ROOT's, not the JVM default locale's: a comma in a
     * log line breaks the {@code key: value} form the console and every log
     * parser read, and the same router would then render its own bandwidth two
     * ways depending on the machine it runs on. Package-visible so the
     * separator can be pinned by test.
     *
     * @param bps the bandwidth in bytes per second
     * @return the value with a B/s, KB/s, MB/s or GB/s unit chosen by magnitude
     */
    static String formatBandwidth(int bps) {
        if (bps >= 1000000000) {
            return String.format(Locale.ROOT, "%.2fGB/s", bps / 1000000000.0);
        } else if (bps >= 1000000) {
            return String.format(Locale.ROOT, "%.2fMB/s", bps / 1000000.0);
        } else if (bps >= 1000) {
            return String.format(Locale.ROOT, "%.2fKB/s", bps / 1000.0);
        } else {
            return bps + "B/s";
        }
    }
    /** <p>Processes the messages when we are the endpoint. */
    private final InboundEndpointProcessor _inboundEndpointProcessor;
    /** <p>Distributes the messages we relay onward. */
    private final InboundMessageDistributor _inboundDistributor;
    /** <p>Reassembles the fragmented lease sets. */
    private final FragmentHandler _handler;
    /** <p>Queue estimating the outbound share used while relaying. */
    private final SyntheticREDQueue _partBWE;

    /** <p>The cached next hop router info. */
    private volatile RouterInfo _nextHopCache;

    /** <p>Time allowed for a next hop lookup. */
    private static final long MAX_LOOKUP_TIME = 15 * 1000L;
    /** <p>Longer lookup time for the inbound gateway. */
    private static final long LONG_MAX_LOOKUP_TIME = 25 * 1000L;
    /** <p>Send priority of the messages we relay. */
    private static final int PRIORITY = OutNetMessage.PRIORITY_PARTICIPATING;
    /**
     * <p>Default bandwidth per tunnel estimate, about 340 Bps, sized for
     * high bandwidth contexts.
     */
    static final int DEFAULT_BW_PER_TUNNEL_ESTIMATE = RouterThrottleImpl.DEFAULT_MESSAGES_PER_TUNNEL_ESTIMATE * 2048 / (10 * 60);

    /**
     * <p>For intermediate tunnel participant (not endpoint).
     *
     * @param ctx the router context supplying the log and the tunnel pools
     * @param config the hop configuration this participant is running, which
     *               carries the bandwidth allocation and RED queue settings
     * @param processor the hop processor that forwards the reassembled message
     *                  to the next hop
     */
    public TunnelParticipant(RouterContext ctx, HopConfig config, HopProcessor processor) {
        this(ctx, config, processor, null);
    }

    /**
     * <p>For inbound tunnel endpoints.
     *
     * @param ctx the router context supplying the log and the tunnel pools
     * @param inEndProc the processor that reassembles and decrypts inbound tunnel
     *                  messages and delivers them to this endpoint's destination
     */
    public TunnelParticipant(RouterContext ctx, InboundEndpointProcessor inEndProc) {
        this(ctx, null, null, inEndProc);
    }

    /**
     * <p>Internal constructor shared by all variants.
     *
     * @param ctx the router context supplying the log and the tunnel pools
     * @param config the hop configuration, null for inbound endpoints
     * @param processor the hop processor, null for inbound endpoints
     * @param inEndProc the inbound endpoint processor, null for intermediate hops
     */
    private TunnelParticipant(RouterContext ctx, HopConfig config, HopProcessor processor,
                              InboundEndpointProcessor inEndProc) {
        _context = ctx;
        _log = ctx.logManager().getLog(TunnelParticipant.class);
        _config = config;
        _processor = processor;
        _inboundEndpointProcessor = inEndProc;

        if ((config == null) || (config.getSendTo() == null)) {
            // Only inbound endpoints or endpoints needing fragment handling need this
            _handler = new FragmentHandler(ctx, new DefragmentedHandler(), true);
            _inboundDistributor = (inEndProc != null) ? new InboundMessageDistributor(ctx, inEndProc.getDestination()) : null;
        } else {
            _handler = null;
            _inboundDistributor = null;
        }

        if (inEndProc == null && config != null) {
            // Set bandwidth and RED queue
            int oldAllocated = config.getAllocatedBW();
            int max = oldAllocated;
            int shareKBps = TunnelDispatcher.getShareBandwidth(ctx);
            if (_log.shouldInfo()) {
                _log.info("TunnelParticipant init - Allocated: " + formatBandwidth(oldAllocated) +
                          " DEFAULT: " + formatBandwidth(DEFAULT_BW_PER_TUNNEL_ESTIMATE) +
                          " Share: " + formatBandwidth(shareKBps * 1000));
            }
            int shareBps = 1000 * shareKBps;
            int reasonableMax = shareBps / 2;
            if (oldAllocated <= DEFAULT_BW_PER_TUNNEL_ESTIMATE || oldAllocated < reasonableMax / 10) {
                max = ctx.tunnelDispatcher().getMaxPerTunnelBandwidth(TunnelDispatcher.Location.PARTICIPANT);
                config.setAllocatedBW(max);
                if (_log.shouldInfo())
                    _log.info("Updated tunnel bandwidth from " + formatBandwidth(oldAllocated) + " to: " + formatBandwidth(max));
            }
            // Dynamic RED thresholds scaled to bandwidth - handle bursts without drops
            int minThreshold = Math.max(2048, max / 4);
            int maxThreshold = Math.max(8192, max);
            _partBWE = new SyntheticREDQueue(ctx, max, minThreshold, maxThreshold);
        } else {
            _partBWE = null;
        }

        if (config != null && config.getSendTo() != null) {
            _nextHopCache = ctx.netDb().lookupRouterInfoLocally(config.getSendTo());
            if (_nextHopCache == null) {
                ctx.netDb().lookupRouterInfo(config.getSendTo(), new Found(ctx), null, LONG_MAX_LOOKUP_TIME);
            }
        }
    }

    /**
     * <p>Handle router info lookup completion.
     */
    private class Found extends JobImpl {
        /**
         * <p>Binds the router context.
         *
         * @param ctx the router context for the job
         */
        public Found(RouterContext ctx) {
            super(ctx);
        }

        /**
         * <p>The name of this job.
         *
         * @return the name this job is listed under in the job queue
         */
        public String getName() {
            return "Verify Next Hop Info Found";
        }

        /**
         * <p>Cache the next hop router info if the lookup completed.
         */
        public void runJob() {
            if (_nextHopCache == null) {
                _nextHopCache = _context.netDb().lookupRouterInfoLocally(_config.getSendTo());
                _context.statManager().addRateData("tunnel.participantLookupSuccess", 1);
            }
        }
    }

    /**
     * <p>Process an incoming tunnel data message.
     *
     * @param msg the 1024 byte tunnel data message that arrived on this tunnel
     * @param recvFrom the hash of the gateway that delivered the message, used
     *                 to blame the hop that mangled or dropped it
     */
    public void dispatch(TunnelDataMessage msg, Hash recvFrom) {
        byte[] data = msg.getData();
        boolean ok;

        // The block we took off the tunnel, counted once, here - the one site every
        // role this class holds arrives through, an intermediate hop of someone
        // else's tunnel and the endpoint of a tunnel we created alike. The message
        // size is what the transport charged for the block, so the tunnel figures
        // and the transport figures are made of the same bytes. A block that fails
        // validation still arrived and still cost us the bandwidth, so it counts.
        if (_config != null) {
            _config.incrementProcessedBytes(msg.getMessageSize(), true);
        } else if (_inboundEndpointProcessor != null) {
            _inboundEndpointProcessor.getConfig().incrementProcessedBytes(msg.getMessageSize(), true);
        }

        if (_processor != null) {
            ok = _processor.process(data, 0, data.length, recvFrom);
        } else if (_inboundEndpointProcessor != null) {
            ok = _inboundEndpointProcessor.retrievePreprocessedData(data, 0, data.length, recvFrom);
        } else {
            ok = false;
        }

        if (!ok) {
            logDispatchFailure(msg);
            if (_config != null) {
                _config.incrementProcessedMessages();
            }
            return;
        }

        if (_config != null && _config.getSendTo() != null) {
            _config.incrementProcessedMessages();
            RouterInfo ri = _nextHopCache;
            if (ri != null) {
                send(_config, msg, ri);
                if (_log.shouldDebug()) {
                    _log.debug("Dispatched " + msg + " directly to next hop [" +
                               _config.getSendTo().toShortBase64() + "]");
                }
            } else {
                _context.netDb().lookupRouterInfo(
                    _config.getSendTo(),
                    new SendJob(_context, msg),
                    new TimeoutJob(_context, msg),
                    MAX_LOOKUP_TIME
                );
                if (_log.shouldInfo()) {
                    _log.info("Looking up next hop [" +
                              _config.getSendTo().toShortBase64() + "] for " + msg);
                }
            }
        } else if (_inboundEndpointProcessor != null) {
            TunnelCreatorConfig cfg = _inboundEndpointProcessor.getConfig();
            cfg.incrementProcessedMessages();
            ok = _handler.receiveTunnelMessage(data, 0, data.length);
            if (ok && _log.shouldDebug()) {
                _log.debug("Received fragment on Inbound Endpoint: " + msg);
            } else if (!ok) {
                blameTunnelPeers(cfg);
            }
        }
    }

    /**
     * <p>Log a failure to dispatch a tunnel data message.
     *
     * @param msg the message that could not be dispatched
     */
    private void logDispatchFailure(TunnelDataMessage msg) {
        if (_log.shouldWarn()) {
            _log.warnThrottled("tp-dispatch-failure",
                               "Failed to dispatch a tunnel data message -> " +
                               (_processor != null ? "The endpoint rejected it" : "No tunnel") +
                               " * MsgID: " + msg.getUniqueId());
        }
    }

    /**
     * <p>Distribute blame among tunnel peers when message processing fails.
     *
     * @param cfg the config of the tunnel whose peers are blamed
     */
    private void blameTunnelPeers(TunnelCreatorConfig cfg) {
        int lenm1 = cfg.getLength() - 1;
        if (lenm1 > 0) {
            int pct = 100 / lenm1;
            for (int i = 0; i < lenm1; i++) {
                Hash h = cfg.getPeer(i);
                if (_log.shouldWarn()) {
                    _log.warnThrottled("tp-blame-hop",
                                       "Blamed a hop for the failed tunnel -> Penalty " + pct + "%" +
                                       " * Peer: [" + h.toShortBase32() + "]" +
                                       "\n* Tunnel length: " + cfg.getLength() + " hops");
                }
                _context.profileManager().tunnelFailed(h, pct);
            }
        }
    }

    /**
     * <p>The number of completed fragmented messages.
     *
     * @return the complete count
     */
    public int getCompleteCount() {
        return _handler != null ? _handler.getCompleteCount() : 0;
    }

    /**
     * <p>The number of failed fragmented messages.
     *
     * @return the failed count
     */
    public int getFailedCount() {
        return _handler != null ? _handler.getFailedCount() : 0;
    }

    /**
     * <p>When the tunnel expires, or -1 if unknown.
     *
     * @return tunnel expiration time, or -1 if unknown
     */
    public long getExpiration() {
        if (_inboundEndpointProcessor != null) {
            return _inboundEndpointProcessor.getConfig().getExpiration();
        }
        if (_config != null) {
            return _config.getExpiration();
        }
        return -1;
    }

    /**
     * <p>Callback for defragmented tunnel messages.
     */
    private class DefragmentedHandler implements FragmentHandler.DefragmentedReceiver {
        /**
         * <p>Receiver distributing defragmented messages to their targets.
         */
        private DefragmentedHandler() {}

        /**
         * <p>Distribute the complete message to its target.
         */
        public void receiveComplete(I2NPMessage msg, Hash toRouter, TunnelId toTunnel) {
            if (_log.shouldDebug()) {
                _log.debug("Successful receipt on Inbound Endpoint of" + msg);
            }
            _inboundDistributor.distribute(msg, toRouter, toTunnel);
        }
    }

    /**
     * <p>Forward a tunnel message to the next hop.
     * Resets the expiration to 20s from now, and drops the message instead of
     * forwarding it once it is more than 75s past its original expiration.
     *
     * @param config the next hop's config, used for the send-to peer
     * @param msg the tunnel data message to forward
     * @param ri the next hop's router info, null to look it up by hash
     */
    private void send(HopConfig config, TunnelDataMessage msg, RouterInfo ri) {
        if (_context.tunnelDispatcher().shouldDropParticipatingMessage(
                TunnelDispatcher.Location.PARTICIPANT,
                TunnelDataMessage.MESSAGE_TYPE, 1024, _partBWE)) {
            return;
        }

        long now = _context.clock().now();
        long oldId = msg.getUniqueId();
        long newId = _context.random().nextLong(I2NPMessage.MAX_ID_VALUE);
        _context.messageHistory().wrap("TunnelDataMessage", oldId, "TunnelDataMessage", newId);
        msg.setUniqueId(newId);
        boolean shouldLogInfo = _log.shouldInfo();

        long originalExpiration = msg.getMessageExpiration();

        // Drop if expired more than 75s ago
        if (originalExpiration < now - 75_000) {
            if (_log.shouldInfo()) {
                long age = now - originalExpiration;
                _log.info("Dropping stale " + msg + " -> Expired " + age + "ms ago (cutoff: 75s)");
            }
            return;
        }

        // Always reset to 20s, but log why
        long expiration = now + 20_000;
        if (shouldLogInfo) {
            if (originalExpiration <= 0) {
                _log.info(msg + " had no expiration set -> Resetting to 20s");
            } else if (originalExpiration < now) {
                long age = now - originalExpiration;
                _log.info(msg + " expired " + age + "ms ago -> Resetting to 20s");
            }
        }

        // Update message and send
        msg.setMessageExpiration(expiration);
        msg.setTunnelId(config.getSendTunnel());

        OutNetMessage m = new OutNetMessage(_context, msg, expiration, PRIORITY, ri);
        _context.outNetMessagePool().add(m);
        // The other half of the hop's traffic: the message it took off the tunnel is
        // counted inbound in dispatch(), this is the same message leaving on the next
        // one. Counted here, at the hand-off to the send queue, because that is the
        // point the hop has committed to carrying it.
        config.incrementProcessedBytes(msg.getMessageSize(), false);
    }

    /**
     * <p>Job to send a message after router lookup completes.
     */
    private class SendJob extends JobImpl {
        /** <p>The message being sent. */
        private final TunnelDataMessage _msg;

        /**
         * <p>The tunnel data message to send after the lookup.
         *
         * @param ctx the router context for the job
         * @param msg the tunnel data message to send after the lookup
         */
        public SendJob(RouterContext ctx, TunnelDataMessage msg) {
            super(ctx);
            _msg = msg;
        }

        /**
         * <p>The name of this job.
         *
         * @return the name this job is listed under in the job queue
         */
        public String getName() {
            return "Participant send after lookup";
        }

        /**
         * <p>Send the queued message once the next hop is found.
         */
        public void runJob() {
            if (_nextHopCache != null) {
                send(_config, _msg, _nextHopCache);
            } else {
                RouterInfo ri = _context.netDb().lookupRouterInfoLocally(_config.getSendTo());
                int stat;
                if (ri != null) {
                    _nextHopCache = ri;
                    send(_config, _msg, ri);
                    stat = 1;
                } else {
                    if (_log.shouldWarn()) {
                        _log.warn("Next hop [" + _config.getSendTo().toShortBase64() +
                                  "] lookup failed -> Message dropped"
                                  + " * Tunnel: " + _config + " * Message: " + _msg);
                    }
                    stat = 0;
                }
                _context.statManager().addRateData("tunnel.participantLookupSuccess", stat);
            }
        }
    }

    /**
     * <p>Job to handle timeout for router lookup.
     */
    private class TimeoutJob extends JobImpl {
        /** <p>The message that failed to send. */
        private final TunnelDataMessage _msg;

        /**
         * <p>The tunnel data message dropped on lookup timeout.
         *
         * @param ctx the router context for the job
         * @param msg the tunnel data message dropped on lookup timeout
         */
        public TimeoutJob(RouterContext ctx, TunnelDataMessage msg) {
            super(ctx);
            _msg = msg;
        }

        /**
         * <p>The name of this job.
         *
         * @return the name this job is listed under in the job queue
         */
        public String getName() {
            return "Participant Next Hop Lookup Timeout";
        }

        /**
         * <p>Drop the message if the next hop lookup timed out.
         */
        public void runJob() {
            if (_nextHopCache != null) return;

            RouterInfo ri = _context.netDb().lookupRouterInfoLocally(_config.getSendTo());
            if (ri != null) {
                _nextHopCache = ri;
                if (_log.shouldWarn()) {
                    _log.warn("Next hop [" + _config.getSendTo().toShortBase64() +
                              "] lookup timed out -> Found it too late, message dropped");
                }
            } else {
                if (_log.shouldWarn()) {
                    _log.warn("Next hop [" + _config.getSendTo().toShortBase64() +
                              "] lookup timed out -> Message dropped");
                }
            }
            _context.statManager().addRateData("tunnel.participantLookupSuccess", 0);
        }
    }

    /**
     * <p>Description of the participant role and its config.
     */
    @Override
    public String toString() {
        return _config != null ? "participant at " + _config : "Inbound Endpoint";
    }
}

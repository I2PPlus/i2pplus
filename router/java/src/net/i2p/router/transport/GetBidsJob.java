package net.i2p.router.transport;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.data.Hash;
import net.i2p.data.i2np.ShortTunnelBuildMessage;
import net.i2p.data.i2np.TunnelBuildMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.MessageSelector;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;

import net.i2p.router.Tuner;
import net.i2p.util.Log;

/**
 * <p>Retrieves transport bids for outbound message delivery.
 * Retrieve a set of bids for a particular outbound message, and if any are found
 * that meet the message's requirements, register the message as in process and
 * pass it on to the transport for processing.
 */
class GetBidsJob {

    /**
     * <p>Stat name for a bid that failed because the message carried no target -
     * it was queued against a peer it no longer holds, so no transport could be
     * asked to bid at all. Registered by {@link TransportManager}, the class
     * that owns the other bid-failure counters on this path.
     */
    static final String STAT_BID_FAIL_NULL_TARGET = "transport.bidFailNullTarget";

    /**
     * <p>Stat name for a bid that was accepted and the message handed to the
     * transport that made it. The four {@code bidFail*} counters on this path
     * had no counterpart, so the only record of a successful dispatch was one
     * INFO line per message - 62,282 of them in a 14-minute ring - and the
     * success and failure halves of the path could not be compared at all.
     * Registered by {@link TransportManager}, like the failure counters.
     */
    static final String STAT_BID_ACCEPTED = "transport.bidAccepted";

    /**
     * <p>Stat name for one of our own tunnel build requests that a transport took off
     * the queue, valued at how long the request waited for that bid.
     * <p>The build path counts what it dispatches and what it never hears back about,
     * and the transport's own {@code bidAccepted} covers every message in the router,
     * so nothing said whether a particular build request ever left. A build that
     * expires with its first hop blamed for silence looks identical to one whose
     * request sat in the outbound queue for five seconds and was written at the very
     * end of its budget. Registered by {@code BuildExecutor}, the class that owns the
     * other {@code tunnel.buildDispatch*} counters.
     *
     * @since 0.9.72+
     */
    static final String STAT_BUILD_DISPATCH_ACCEPTED = "tunnel.buildDispatchTransportAccepted";

    /**
     * <p>Stat name for one of our own tunnel build requests that was dropped before any
     * transport wrote it - no target, banlisted, expired in the queue, or no transport
     * bid. Valued at the request's age when it was dropped.
     * <p>These builds are counted as expirations and blamed on a silent hop, and the
     * hop never received a byte. Registered by {@code BuildExecutor}, like the
     * accepted counter.
     *
     * @since 0.9.72+
     */
    static final String STAT_BUILD_DISPATCH_REFUSED = "tunnel.buildDispatchTransportRefused";

    /**
     * <p>Pure decision: is this I2NP message type one of the two build request forms
     * this router sends?
     *
     * @param typeId the I2NP message type id, from
     *               {@link OutNetMessage#getMessageTypeId()}
     * @return true for a long (21) or short (25) tunnel build request
     * @since 0.9.72+
     */
    static boolean isBuildRequest(int typeId) {
        return typeId == TunnelBuildMessage.MESSAGE_TYPE ||
               typeId == ShortTunnelBuildMessage.MESSAGE_TYPE;
    }

    /**
     * <p>Records the transport half of one of our build dispatches: whether a transport
     * took the request or it was dropped on the way there.
     * <p>Every other message in the router is ignored - the build pools are the only
     * consumer of this split, and counting all messages would duplicate
     * {@link #STAT_BID_ACCEPTED}.
     *
     * @param context the router context whose stat manager records the counter
     * @param msg the outbound message being dispatched or dropped
     * @param accepted true when a transport took the message
     * @since 0.9.72+
     */
    static void noteBuildDispatch(RouterContext context, OutNetMessage msg, boolean accepted) {
        if (!isBuildRequest(msg.getMessageTypeId()))
            return;
        context.statManager().addRateData(accepted ? STAT_BUILD_DISPATCH_ACCEPTED
                                                   : STAT_BUILD_DISPATCH_REFUSED,
                                         msg.getLifetime());
    }

    /**
     * <p>Constructor. Bid collection is driven entirely by the static {@link #getBids}
     * from the context, transport manager and message it is handed, so an
     * instance carries no state.
     */
    GetBidsJob() {}

    /**
     * <p>Transport bids for a message and send it if a suitable bid is found.
     * @param context the router context, used for stats, banlist and clock lookups
     * @param tmgr the transport manager asked to collect the bids from every available transport
     * @param msg the outbound message to bid on, dispatched on the lowest acceptable bid
     */
    static void getBids(RouterContext context, TransportManager tmgr, OutNetMessage msg) {
        if (msg.getFailedTransportCount() > 1) {
            context.statManager().addRateData("transport.bidFailAllTransports", msg.getLifetime());
            fail(context, msg);
            return;
        }

        int maxAge = Tuner.getMaxDispatchAgeMs();
        if (maxAge > 0 && msg.getLifetime() > maxAge) {
            context.statManager().addRateData("transport.dispatchExpired", msg.getLifetime());
            fail(context, msg);
            return;
        }
        Log log = context.logManager().getLog(GetBidsJob.class);
        RouterInfo target = msg.getTarget();
        if (target == null) {
            context.statManager().addRateData(STAT_BID_FAIL_NULL_TARGET, msg.getLifetime());
            fail(context, msg);
            return;
        }
        Hash to = target.getIdentity().getHash();
        msg.timestamp("Bid");

        if (context.banlist().isBanlisted(to)) {
            if (log.shouldInfo())
                log.info("Attempted to send message to banlisted peer [" + to.toShortBase64() + "]");
            context.statManager().addRateData("transport.bidFailBanlisted", msg.getLifetime());
            fail(context, msg);
            return;
        }

        Hash us = context.routerHash();
        if (to.equals(us)) {
            if (log.shouldError())
                log.error("Refusing to send a message to ourselves (MsgID " + msg.getMessageId() +
                          ' ' + msg.getMessageType() + ')');
            context.statManager().addRateData("transport.bidFailSelf", msg.getLifetime());
            fail(context, msg);
            return;
        }

        TransportBid bid = tmgr.getNextBid(msg);
        if (bid == null) {
            int failedCount = msg.getFailedTransportCount();
            if (failedCount == 0) {
                // No transport was even attempted, so nothing here is evidence of
                // misbehaviour: it means we hold no usable route to the peer. Their
                // addresses may be stale, may advertise only a transport we lack,
                // or they may be behind NAT we cannot traverse. This branch used to
                // banlist them for "No transports", which punished a peer for our
                // own reachability gap and outlived their return. Repeats are not a
                // stronger signal -- a peer behind restrictive NAT lands here on
                // every attempt, forever -- so counting them would penalise exactly
                // the participants least able to route back to us. Record the stat
                // and stop. TransportManager's unreachable branch is the matching
                // decision once a transport has actually been tried and failed.
                context.statManager().addRateData("transport.bidFailNoTransports", msg.getLifetime());
                if (log.shouldLog(Log.DEBUG))
                    log.debug("No transport bid for [" + to.toShortBase64()
                              + "] * No route on file -> Peer not banned");
            } else if (failedCount >= tmgr.getTransportCount()) {
                // Every transport was tried and every one failed. This branch does
                // carry an attempt, which is why it is the one that would justify
                // escalating -- but a single dispatch failing is still weak evidence,
                // so it records a stat and leaves the judgement to the peer profile.
                context.statManager().addRateData("transport.bidFailAllTransports", msg.getLifetime());
            }
            fail(context, msg);
        } else {
            // The bid's cost is the latency the transport quoted for reaching the
            // peer, which is what the bid ranking chose it on.
            context.statManager().addRateData(STAT_BID_ACCEPTED, bid.getLatencyMs());
            noteBuildDispatch(context, msg, true);
            if (log.shouldDebug())
                log.debug("[" + bid.getTransport().getStyle() + "] Bid accepted" +
                          " -> Handing the message to the transport" +
                          " * Cost: " + bid.getLatencyMs() + "ms");
            bid.getTransport().send(msg);
        }
    }

    /**
     * <p>Fail a message and trigger failure callbacks.
     * @param context the router context, whose job queue receives the failure callbacks
     * @param msg the outbound message being dropped; it is unregistered from the message registry
     */
    static void fail(RouterContext context, OutNetMessage msg) {
        noteBuildDispatch(context, msg, false);
        if (msg.getOnFailedSendJob() != null) {
            context.jobQueue().addJob(msg.getOnFailedSendJob());
        }
        if (msg.getOnFailedReplyJob() != null) {
            context.jobQueue().addJob(msg.getOnFailedReplyJob());
        }
        MessageSelector selector = msg.getReplySelector();
        if (selector != null) {
            context.messageRegistry().unregisterPending(msg);
        }

        context.profileManager().messageFailed(msg.getTarget().getIdentity().getHash());

        msg.discardData();
    }

}

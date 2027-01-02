package net.i2p.router.message;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.TunnelGatewayMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.Job;
import net.i2p.router.JobImpl;
import net.i2p.router.MessageSelector;
import net.i2p.router.OutNetMessage;
import net.i2p.router.ReplyJob;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Send a message directly to another router (not through a tunnel).
 * <p>
 * Used by {@link HandleGarlicMessageJob} to forward decrypted cloves to their
 * target router or tunnel gateway. Also used by netdb for database
 * store/lookup replies.
 * <p>
 * Safe to run inline via {@link #runJob()}. If the RouterInfo for the Hash is not
 * found locally, it will queue a lookup and register itself to be run
 * again when the lookup succeeds or times out.
 */
public class SendMessageDirectJob extends JobImpl {
    /** <p>Logger for the direct send job. */
    private final Log _log;
    /** <p>The message to send. */
    private final I2NPMessage _message;
    /** <p>The hash of the target router. */
    private final Hash _targetHash;
    /** <p>The target's router info, once found. */
    private RouterInfo _router;
    /** <p>When the message is too old to send. */
    private final long _expiration;
    /** <p>Send priority of the message. */
    private final int _priority;
    /** <p>Job run after a successful send. */
    private final Job _onSend;
    /** <p>Job run when the reply arrives. */
    private final ReplyJob _onSuccess;
    /** <p>Job run when the send fails. */
    private final Job _onFail;
    /** <p>Selector matching the expected reply. */
    private final MessageSelector _selector;
    /** <p>True once the floodfill search started. */
    private volatile boolean _alreadySearched;
    /** <p>True once the message was sent. */
    private volatile boolean _sent;
    /** <p>When to start the floodfill search. */
    private long _searchOn;
    /** <p>Random mask for the message id bloom filter. */
    private final long _msgIDBloomXor;

    /**
     * <p>Send a message directly to a peer.
     *
     * @param ctx the router context
     * @param message the message to send
     * @param toPeer may be ourselves
     * @param timeoutMs milliseconds to wait for delivery; under 5000 is raised to 10000
     * @param priority the OutNetMessage priority, one of the MessageContext constants
     */
    public SendMessageDirectJob(RouterContext ctx, I2NPMessage message, Hash toPeer, int timeoutMs, int priority) {
        this(ctx, message, toPeer, null, null, null, null, timeoutMs, priority, 0);
    }

    /**
     * <p>Send a message directly to a peer with an XOR mask.
     *
     * @param ctx the router context
     * @param message the message to send
     * @param toPeer may be ourselves
     * @param timeoutMs milliseconds to wait for delivery; under 5000 is raised to 10000
     * @param priority the OutNetMessage priority, one of the MessageContext constants
     * @param msgIDBloomXor value to xor the messageID with before passing to the InNetMessagePool, may be 0
     */
    public SendMessageDirectJob(RouterContext ctx, I2NPMessage message, Hash toPeer, int timeoutMs, int priority, long msgIDBloomXor) {
        this(ctx, message, toPeer, null, null, null, null, timeoutMs, priority, msgIDBloomXor);
    }

    /**
     * <p>Send a message directly to a peer with reply handling.
     *
     * @param ctx the router context
     * @param message the message to send
     * @param toPeer may be ourselves
     * @param onSuccess may be null
     * @param onFail may be null
     * @param selector selects which reply triggers onSuccess, or null to accept any reply
     * @param timeoutMs milliseconds to wait for delivery; under 5000 is raised to 10000
     * @param priority the OutNetMessage priority, one of the MessageContext constants
     */
    public SendMessageDirectJob(RouterContext ctx, I2NPMessage message, Hash toPeer, ReplyJob onSuccess,
                                Job onFail, MessageSelector selector, int timeoutMs, int priority) {
        this(ctx, message, toPeer, null, onSuccess, onFail, selector, timeoutMs, priority, 0);
    }

    /**
     * <p>Send a message directly to a peer with reply handling and XOR mask.
     *
     * @param ctx the router context
     * @param message the message to send
     * @param toPeer may be ourselves
     * @param onSuccess may be null
     * @param onFail may be null
     * @param selector selects which reply triggers onSuccess, or null to accept any reply
     * @param timeoutMs milliseconds to wait for delivery; under 5000 is raised to 10000
     * @param priority the OutNetMessage priority, one of the MessageContext constants
     * @param msgIDBloomXor value to xor the messageID with before passing to the InNetMessagePool, may be 0
     */
    public SendMessageDirectJob(RouterContext ctx, I2NPMessage message, Hash toPeer, ReplyJob onSuccess,
                                Job onFail, MessageSelector selector, int timeoutMs, int priority, long msgIDBloomXor) {
        this(ctx, message, toPeer, null, onSuccess, onFail, selector, timeoutMs, priority, msgIDBloomXor);
    }

    /**
     * <p>Send a message directly to a peer with full options.
     *
     * @param ctx the router context
     * @param message the message to send
     * @param toPeer may be ourselves
     * @param onSend may be null
     * @param onSuccess may be null
     * @param onFail may be null
     * @param selector selects which reply triggers onSuccess, or null to accept any reply
     * @param timeoutMs milliseconds to wait for delivery; under 5000 is raised to 10000
     * @param priority the OutNetMessage priority, one of the MessageContext constants
     * @param msgIDBloomXor value to xor the messageID with before passing to the InNetMessagePool, may be 0
     */
    public SendMessageDirectJob(RouterContext ctx, I2NPMessage message, Hash toPeer, Job onSend, ReplyJob onSuccess,
                                Job onFail, MessageSelector selector, int timeoutMs, int priority, long msgIDBloomXor) {
        super(ctx);
        _log = getContext().logManager().getLog(SendMessageDirectJob.class);
        _msgIDBloomXor = msgIDBloomXor;
        _message = message;
        _targetHash = toPeer;
        if (timeoutMs < 5*1000) {
            if (_log.shouldWarn())
                _log.warn("Very little time (" + timeoutMs + "ms) allocated to send direct message -> Setting to 10s");
            _expiration = ctx.clock().now() + 10*1000;
        } else {
            _expiration = timeoutMs + ctx.clock().now();
        }
        _priority = priority;
        _onSend = onSend;
        _onSuccess = onSuccess;
        _onFail = onFail;
        _selector = selector;
        if (message == null)
            throw new IllegalArgumentException("Attempt to send a null message");
        if (_targetHash == null)
            throw new IllegalArgumentException("Attempt to send a message to a null peer");
    }

    @Override
    public String getName() { return "Send Direct Message"; }

    /**
     * <p>Simple class name of the message being sent, unwrapping a
     * {@link TunnelGatewayMessage} to its inner message for a more
     * informative log entry.
     *
     * @return the simple class name of the message type
     */
    private String messageTypeName() {
        I2NPMessage m = _message;
        if (m instanceof TunnelGatewayMessage)
            m = ((TunnelGatewayMessage) m).getMessage();
        return m.getClass().getSimpleName();
    }

    /**
     * <p>The row for a send whose message aged out before the job ran.
     * <p>No "message" after the type name. Every I2NP message class is named for what
     * it is, so the live rows read {@code DatabaseSearchReplyMessage message} - the
     * word repeating the tail of the value beside it - on 374 of them in one 7h
     * window.
     *
     * @param typeName the message type, from {@link #messageTypeName()}
     * @param targetTag the peer in the bracketed six-character form the console
     *                  linkifier parses
     * @param expiredMs how far past its own deadline the message was when the job
     *                  ran, in ms
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String timeoutRow(String typeName, String targetTag, long expiredMs) {
        return "Timed out sending " + typeName + " to [" + targetTag + "] -> Expired " +
               DataHelper.formatDuration(expiredMs) + " ago";
    }

    /**
     * <p>The row for a send that asked the netdb for the peer and got nothing back.
     * <p>The search time goes through the duration formatter. The row printed the raw
     * millisecond difference, which reads as a count of nothing and put a four-digit
     * number where a duration belongs.
     *
     * @param targetTag the peer in the bracketed six-character form
     * @param typeName the message type that could not be sent
     * @param searchMs how long the lookup had run when it was given up on, in ms
     * @return the row, packed onto as few lines as the column holds, never null
     * @since 0.9.72+
     */
    static String notFoundRow(String targetTag, String typeName, long searchMs) {
        return Log.packRow("Unable to find router [" + targetTag + "] -> Not sent",
                           "Message: " + typeName,
                           "Searched: " + DataHelper.formatDuration(searchMs));
    }

    public void runJob() {
        long now = getContext().clock().now();

        if (_expiration < now) {
            if (_log.shouldWarn()) {
                _log.warn(timeoutRow(messageTypeName(), _targetHash.toShortBase64(),
                                     now - _expiration));
                if (_log.shouldDebug())
                    _log.debug("Message details:" + _message);
            }
            if (_onFail != null)
                getContext().jobQueue().addJob(_onFail);
            return;
        }

        if (_router != null) {
            if (_log.shouldDebug())
                _log.debug("Router specified, sending direct message");
            send();
        } else {
            _router = getContext().netDb().lookupRouterInfoLocally(_targetHash);
            if (_router != null) {
                if (_log.shouldDebug())
                    _log.debug("Router not specified but lookup found it");
                send();
            } else {
                if (!_alreadySearched) {
                    if (_log.shouldDebug())
                        _log.debug("Router not specified, so we're looking for it");
                    getContext().netDb().lookupRouterInfo(_targetHash, this, this,
                                                          _expiration - getContext().clock().now());
                    _searchOn = getContext().clock().now();
                    _alreadySearched = true;
                } else {
                    if (_log.shouldInfo()) {
                        _log.info(notFoundRow(_targetHash.toShortBase64(), messageTypeName(),
                                              getContext().clock().now() - _searchOn));
                        if (_log.shouldDebug())
                            _log.debug("Message details:" + _message);
                    }
                    if (_onFail != null)
                        getContext().jobQueue().addJob(_onFail);
                }
            }
        }
    }

    /** <p>Sends the message to the target's router info. */
    private void send() {
        if (_sent) {
            if (_log.shouldWarn())
                _log.warn("Message already sent -> Not resent");
            return;
        }
        _sent = true;
        Hash to = _router.getIdentity().getHash();
        Hash us = getContext().routerHash();
        if (us.equals(to)) {
            if (_selector != null) {
                OutNetMessage outM = new OutNetMessage(getContext(), _message, _expiration, _priority, _router);
                outM.setOnFailedReplyJob(_onFail);
                outM.setOnFailedSendJob(_onFail);
                outM.setOnReplyJob(_onSuccess);
                outM.setOnSendJob(_onSend);
                outM.setReplySelector(_selector);
                getContext().messageRegistry().registerPending(outM);
            }

            if (_onSend != null)
                getContext().jobQueue().addJob(_onSend);

            getContext().inNetMessagePool().add(_message, _router.getIdentity(), null, _msgIDBloomXor);

            if (_log.shouldDebug())
                _log.debug("Adding " + _message.getClass().getName() +
                           " to Inbound message pool as it was destined for ourselves");
        } else {
            OutNetMessage msg = new OutNetMessage(getContext(), _message, _expiration, _priority, _router);
            msg.setOnFailedReplyJob(_onFail);
            msg.setOnFailedSendJob(_onFail);
            msg.setOnReplyJob(_onSuccess);
            msg.setOnSendJob(_onSend);
            msg.setReplySelector(_selector);
            getContext().outNetMessagePool().add(msg);
            if (_log.shouldDebug())
                _log.debug("Adding " + _message.getClass().getName() + " to Outbound message pool targeting [" +
                           _router.getIdentity().getHash().toShortBase64() + "]");
        }
    }
}

package net.i2p.router.message;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import net.i2p.data.SessionKey;
import net.i2p.data.SessionTag;
import net.i2p.data.i2np.GarlicMessage;
import net.i2p.router.Job;
import net.i2p.router.JobImpl;
import net.i2p.router.MessageSelector;
import net.i2p.router.OutNetMessage;
import net.i2p.router.ReplyJob;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

import java.util.HashSet;
import java.util.Set;

/**
 * <p>Build a garlic message from config, encrypt it, and enqueue it for delivery.
 *
 */
public class SendGarlicJob extends JobImpl {
    /** <p>Logger for the send rows this job writes as it hands the message over.</p> */
    private Log _log;
    /** <p>Recipient, message, certificate and session tags to wrap.</p> */
    private GarlicConfig _config;
    /** <p>Job queued once the message has been sent.</p> */
    private Job _onSend;
    /** <p>Job queued when the send fails or times out.</p> */
    private Job _onSendFailed;
    /** <p>Job queued when a reply matching the selector arrives.</p> */
    private ReplyJob _onReply;
    /** <p>Job queued when the reply fails or times out.</p> */
    private Job _onReplyFailed;
    /** <p>How long to wait for the reply before timing the send out, in ms.</p> */
    private long _timeoutMs;
    /** <p>Priority the outbound message is queued at.</p> */
    private int _priority;
    /** <p>Picks which incoming message is the reply to this send.</p> */
    private MessageSelector _replySelector;
    /** <p>The garlic message once wrapped, null until it is built.</p> */
    private GarlicMessage _message;
    /** <p>Session key wrapped into the garlic clove.</p> */
    private SessionKey _wrappedKey;
    /** <p>Session tags wrapped into the garlic clove.</p> */
    private Set<SessionTag> _wrappedTags;

    /**
     * <p>Send a garlic message and invoke the appropriate callbacks on reply, failure,
     * or timeout, wrapping a fresh session key and no tags.
     *
     * @param ctx the router context the job runs in; it supplies the log and must not be null
     * @param config the recipient, the message, the certificate and the tags to wrap
     * @param onSend queued after the ping is successful
     * @param onSendFailed queued after the ping fails or times out
     * @param onReply queued when a message matching {@code replySelector} arrives
     * @param onReplyFailed queued when that reply fails or times out
     * @param timeoutMs how long to wait before timing out, in ms
     * @param priority how high to queue the outbound message
     * @param replySelector picks which incoming message answers this send
     */
    public SendGarlicJob(RouterContext ctx, GarlicConfig config, Job onSend, Job onSendFailed, ReplyJob onReply, Job onReplyFailed, long timeoutMs, int priority, MessageSelector replySelector) {
        this(ctx, config, onSend, onSendFailed, onReply, onReplyFailed, timeoutMs, priority, replySelector, new SessionKey(), new HashSet<SessionTag>());
    }

    /**
     * <p>The same send with the session key and tags to wrap, for a test that has
     * already established the session the clove is built for.
     *
     * @param ctx the router context the job runs in; it supplies the log and must not be null
     * @param config the recipient, the message, the certificate and the tags to wrap
     * @param onSend queued after the ping is successful
     * @param onSendFailed queued after the ping fails or times out
     * @param onReply queued when a message matching {@code replySelector} arrives
     * @param onReplyFailed queued when that reply fails or times out
     * @param timeoutMs how long to wait before timing out, in ms
     * @param priority how high to queue the outbound message
     * @param replySelector picks which incoming message answers this send
     * @param wrappedKey the session key to wrap into the clove
     * @param wrappedTags the session tags to wrap into the clove
     * @throws IllegalArgumentException if there is no config, or it names no recipient
     */
    public SendGarlicJob(RouterContext ctx, GarlicConfig config, Job onSend, Job onSendFailed, ReplyJob onReply, Job onReplyFailed, long timeoutMs, int priority, MessageSelector replySelector, SessionKey wrappedKey, Set<SessionTag> wrappedTags) {
        super(ctx);
        _log = ctx.logManager().getLog(SendGarlicJob.class);
        if (config == null) throw new IllegalArgumentException("No config specified");
        if (config.getRecipient() == null) throw new IllegalArgumentException("No recipient in the config");
        // _target = target;
        _config = config;
        _onSend = onSend;
        _onSendFailed = onSendFailed;
        _onReply = onReply;
        _onReplyFailed = onReplyFailed;
        _timeoutMs = timeoutMs;
        _priority = priority;
        _replySelector = replySelector;
        _message = null;
        _wrappedKey = wrappedKey;
        _wrappedTags = wrappedTags;
    }

    public String getName() {
        return "Build Garlic Message";
    }

    public void runJob() {
        long before = getContext().clock().now();
        _message = GarlicMessageBuilder.buildMessage(getContext(), _config, _wrappedKey, _wrappedTags, getContext().sessionKeyManager());
        long after = getContext().clock().now();
        if ((after - before) > 1000) {
            if (_log.shouldWarn()) {
                _log.warn("Building the garlic took too long -> " +
                          "Duration: " + (after - before) + "ms");
            }
        } else {
            if (_log.shouldDebug()) _log.debug("Building the garlic was fast -> Duration: " + (after - before) + "ms");
        }
        getContext().jobQueue().addJob(new SendJob(getContext()));
    }

    private class SendJob extends JobImpl {
        public SendJob(RouterContext enclosingContext) {
            super(enclosingContext);
        }

        public String getName() {
            return "Send Built Garlic Message";
        }

        public void runJob() {
            if (_log.shouldInfo()) {
                if (_config.getRecipient() != null) {
                    String router = _config.getRecipient().getIdentity().getHash().toBase64().substring(0, 6);
                    _log.info(Log.packRow("Garlic message ready -> Sending it to a known peer",
                                          "Router: [" + router + ']'));
                } else {
                    _log.info(Log.packRow("Garlic message ready -> Sending it to a public key",
                                          "Key: " + Log.bounded(String.valueOf(_config.getRecipientPublicKey()),
                                                                 Log.segmentBudget("Key: "))));
                }
            }
            sendGarlic();
        }
    }

    private void sendGarlic() {
        long when = _message.getMessageExpiration(); // + Router.CLOCK_FUDGE_FACTOR;
        OutNetMessage msg = new OutNetMessage(getContext(), _message, when, _priority, _config.getRecipient());
        msg.setOnFailedReplyJob(_onReplyFailed);
        msg.setOnFailedSendJob(_onSendFailed);
        msg.setOnReplyJob(_onReply);
        msg.setOnSendJob(_onSend);
        msg.setReplySelector(_replySelector);
        // msg.setTarget(_target);
        getContext().outNetMessagePool().add(msg);
        _log.debug("Garlic message added to outbound network message pool");
    }
}

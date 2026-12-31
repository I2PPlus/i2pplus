package net.i2p.router;

import java.io.Writer;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.i2np.DatabaseLookupMessage;
import net.i2p.stat.RateConstants;
import net.i2p.data.i2np.DatabaseSearchReplyMessage;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.DeliveryStatusMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.TunnelDataMessage;
import net.i2p.data.i2np.TunnelGatewayMessage;
import net.i2p.data.router.RouterIdentity;
import net.i2p.util.I2PThread;
import net.i2p.util.Log;

/**
 * <p>Receives and dispatches inbound network messages with configurable processing modes.
 * Handles message routing, job queuing, and concurrent processing for efficient inbound traffic management.
 * <p>Dispatching can operate in different modes configured by transport layer:
 * - Direct dispatch on caller thread (low latency),
 * - Queued dispatch with threaded processing for higher concurrency.</p>
 * <p>Thread-safe queues from java.util.concurrent provide efficient,
 * lock-free concurrency, minimizing blocking and wake overhead.</p>
 */
public class InNetMessagePool implements Service {

    /**
     * <p>Wrapper class to pair tunnel data messages with their sender hash.
     * Ensures message and sender are always processed together to prevent mismatches.
     */
    private static class QueuedMessage {
        /** <p>The message waiting to be handled. */
        final I2NPMessage message;
        /** <p>The peer the message came from. */
        final Hash from;
        /**
         * <p>Records one queued message.
         *
         * @param m the message to handle
         * @param f the peer it came from
         */
        QueuedMessage(I2NPMessage m, Hash f) { message = m; from = f; }
    }

    /** <p>Logger for the message pool. */
    private final Log _log;
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Job builders, indexed by message type. */
    private final HandlerJobBuilder[] _handlerJobBuilders;

    /**
     * <p>Concurrent queue for pending tunnel data messages with their sender hashes.
     * Used only when dispatching is not direct.
     * Uses QueuedMessage wrapper to ensure message/sender pairing is preserved.
     */
    private final LinkedBlockingQueue<QueuedMessage> _pendingDataMessages;
    /** <p>Messages waiting for a gateway job. */
    private final LinkedBlockingQueue<I2NPMessage> _pendingGatewayMessages;

    /** <p>Job handling messages on the caller's thread. */
    private SharedShortCircuitDataJob _shortCircuitDataJob;
    /** <p>Gateway job handling messages directly. */
    private SharedShortCircuitGatewayJob _shortCircuitGatewayJob;

    /** <p>True while the pool is running. */
    private final AtomicBoolean _alive = new AtomicBoolean(false);
    /** <p>True to handle messages on job threads. */
    private final boolean _dispatchThreaded;

    /** <p>Config flags for dispatch mode. */
    private static final String PROP_DISPATCH_THREADED = "router.dispatchThreaded";
    /** <p>Default for threaded dispatch. */
    private static final boolean DEFAULT_DISPATCH_THREADED = false;

    /** <p>Config key for direct dispatch. */
    private static final String PROP_DISPATCH_DIRECT = "router.dispatchDirect";
    /** <p>Default for direct dispatch. */
    private static final boolean DEFAULT_DISPATCH_DIRECT = true;

    /** <p>True to handle some messages without a job. */
    private final boolean DISPATCH_DIRECT;

    /** <p>Maximum valid I2NP message type. */
    private static final int MAX_I2NP_MESSAGE_TYPE = 31;
    /** <p>Clock latitude allowed for delivery times. */
    private static final int MAX_DELIVERY_SKEW = 5000; // 5s latitude
    /** <p>Rate stat periods for the pool statistics. */
    private static final long[] RATES = RateConstants.BASIC_RATES;

    /**
     * <p>Message pool for processing inbound I2NP messages.
     * Initializes message queues according to configuration properties.
     *
     * @param context router context for environment access
     */
    public InNetMessagePool(RouterContext context) {
        _context = context;
        _handlerJobBuilders = new HandlerJobBuilder[MAX_I2NP_MESSAGE_TYPE + 1];
        _dispatchThreaded = _context.getProperty(PROP_DISPATCH_THREADED, DEFAULT_DISPATCH_THREADED);
        DISPATCH_DIRECT = !_dispatchThreaded && _context.getProperty(PROP_DISPATCH_DIRECT, DEFAULT_DISPATCH_DIRECT);

        if (DISPATCH_DIRECT) {
            _pendingDataMessages = null;
            _pendingGatewayMessages = null;
        } else {
            _pendingDataMessages = new LinkedBlockingQueue<>();
            _pendingGatewayMessages = new LinkedBlockingQueue<>();
            _shortCircuitDataJob = new SharedShortCircuitDataJob(context);
            _shortCircuitGatewayJob = new SharedShortCircuitGatewayJob(context);
        }

        _log = _context.logManager().getLog(InNetMessagePool.class);
        _context.statManager().createRateStat("inNetPool.dropped", "How often we drop a message", "InNetPool", RATES);
        _context.statManager().createRateStat("inNetPool.droppedDeliveryStatusDelay", "Notification latency for dropped messages (ms)", "InNetPool", RATES);
        _context.statManager().createRateStat("inNetPool.duplicate", "How often we receive a duplicate message", "InNetPool", RATES);
        _context.statManager().createRateStat("inNetPool.droppedDbLookupResponseMessage", "DbLookup response messages dropped as invalid or duplicate", "InNetPool", RATES);
        if (!DISPATCH_DIRECT) {
            _context.statManager().createRequiredRateStat("inNetPool.dataQueueSize", "Inbound tunnel data message queue depth", "InNetPool", RATES);
            _context.statManager().createRequiredRateStat("inNetPool.gatewayQueueSize", "Inbound tunnel gateway message queue depth", "InNetPool", RATES);
        }
    }

    /**
     * <p>Registers or replaces a HandlerJobBuilder for a given message type.
     *
     * @param i2npMessageType I2NP message type (0 to MAX_I2NP_MESSAGE_TYPE)
     * @param builder handler job builder for this type
     * @return previous builder registered for this type, or null if none
     * @throws ArrayIndexOutOfBoundsException if message type out of bounds
     */
    public synchronized HandlerJobBuilder registerHandlerJobBuilder(int i2npMessageType, HandlerJobBuilder builder) {
        HandlerJobBuilder old = _handlerJobBuilders[i2npMessageType];
        _handlerJobBuilders[i2npMessageType] = builder;
        return old;
    }

    /**
     * <p>Adds a new inbound message to be processed.
     * <p>The message is either dispatched directly or queued for processing,
     * depending on configuration. It supports detection of duplicates, expired
     * messages, and dispatches messages to appropriate handlers or jobs.</p>
     *
     * @param messageBody the inbound message to add, not null
     * @param fromRouter the router identity the message is from, may be null
     * @param fromRouterHash the hash of the router it is from, may be null (will be computed if so)
     * @return -1 if message dropped due to validation or errors, 0 otherwise
     */
    public int add(I2NPMessage messageBody, RouterIdentity fromRouter, Hash fromRouterHash) {
        return add(messageBody, fromRouter, fromRouterHash, 0);
    }

    /**
     * <p>Adds a new inbound message with optional bloom filter XOR id.
     *
     * @param messageBody message to add (non-null)
     * @param fromRouter source router identity (may be null)
     * @param fromRouterHash source router hash (may be null, computed if null)
     * @param msgIDBloomXor XOR value for message unique ID in bloom filter
     * @return -1 if invalid or duplicate message, 0 otherwise
     */
    public int add(I2NPMessage messageBody, RouterIdentity fromRouter, Hash fromRouterHash, long msgIDBloomXor) {
        final MessageHistory history = _context.messageHistory();
        final boolean doHistory = history.getDoLog();

        long exp = messageBody.getMessageExpiration();

        if (_log.shouldDebug()) {
            _log.debug("Received " + messageBody.getClass().getSimpleName() +
                " -> MsgID: " + messageBody.getUniqueId() +
                " * XOR MsgID: " + messageBody.getUniqueId(msgIDBloomXor) +
                expiryClause(exp, _context.clock().now()));
        }

        int type = messageBody.getType();
        String invalidReason = null;
        if (type == TunnelDataMessage.MESSAGE_TYPE) {
            invalidReason = _context.messageValidator().validateMessage(exp);
        } else {
            invalidReason = _context.messageValidator().validateMessage(messageBody.getUniqueId(msgIDBloomXor), exp);
        }

        if (invalidReason != null) {
            handleInvalidMessage(messageBody, invalidReason, fromRouter, fromRouterHash, doHistory, msgIDBloomXor);
            return -1;
        }

        boolean jobFound = false;
        boolean allowMatches = true;

        switch (type) {
            case TunnelGatewayMessage.MESSAGE_TYPE:
                shortCircuitTunnelGateway(messageBody);
                allowMatches = false;
                break;
            case TunnelDataMessage.MESSAGE_TYPE:
                shortCircuitTunnelData(messageBody, fromRouterHash);
                allowMatches = false;
                break;
            case DatabaseStoreMessage.MESSAGE_TYPE:
                jobFound = processDatabaseStoreMessage(messageBody, fromRouter, fromRouterHash, doHistory);
                allowMatches = false;
                break;
            default:
                if (type > 0 && type < _handlerJobBuilders.length) {
                    HandlerJobBuilder builder = _handlerJobBuilders[type];
                    if (_log.shouldDebug()) {
                        _log.debug("Adding " + messageBody.getClass().getSimpleName() + " to the pool \n* Builder: " + builder);
                    }
                    if (builder != null) {
                        Job job = builder.createJob(messageBody, fromRouter, fromRouterHash);
                        if (job != null) {
                            _context.jobQueue().addJob(job);
                            jobFound = true;
                        }
                    }
                }
                break;
        }

        if (allowMatches) {
            int replies = handleReplies(messageBody);
            if (replies <= 0 && !jobFound) {
                handleDroppedUnmatchedMessage(messageBody, fromRouter, fromRouterHash, doHistory);
            } else if (doHistory) {
                history.receiveMessage(messageBody.getClass().getName(), messageBody.getUniqueId(msgIDBloomXor),
                    messageBody.getMessageExpiration(), fromRouterHash, true);
            }
        } else if (doHistory) {
            history.receiveMessage(messageBody.getClass().getName(), messageBody.getUniqueId(msgIDBloomXor),
                messageBody.getMessageExpiration(), fromRouterHash, true);
        }
        return 0;
    }

    /**
     * <p>The message's expiry as a duration from now, for a log segment.
     * <p>A wall-clock date asks the reader to subtract the log line's own timestamp, and it
     * reads as the cause of the drop even when the reason is a duplicate: 160 of these lines
     * in one live router's 133-minute window carried dates such as
     * {@code Expires: Sat Nov 21 14:23:59 GMT 2026} seven seconds in the future, beside a
     * reason of "Duplicate message".
     * <p>The past form is keyed {@code Past expiry}. The head of an expired message's row
     * already says the message expired, and with the sender now on that head the row runs to
     * the column, so the label that repeats the head is the first thing that can go. The
     * duration is how far past its deadline the sender's clock was.
     *
     * @param expiration the message expiry, in ms since the epoch
     * @param now the current time from the router clock, in ms since the epoch
     * @return a {@code " * key: duration"} segment, never null
     * @since 0.9.72+
     */
    static String expiryClause(long expiration, long now) {
        return expiration >= now
            ? " * Expires in: " + DataHelper.formatDuration(expiration - now)
            : " * Past expiry: " + DataHelper.formatDuration(now - expiration);
    }

    /**
     * <p>The filter's collision rate, as a segment of the drop's row.
     * <p>A full bloom filter calls a message a duplicate without having seen it, so the rate is
     * what qualifies the claim, and it belongs beside the XOR id and the expiry it is read with
     * - a second rendered line for one number is the defect this replaces.
     * <p>The validator's running duplicate count is not here, and that is a correction, not a
     * loss. It is a total since boot and not a property of the message being dropped, and it
     * read as though it were: a live router wrote {@code Duplicates: 1}, {@code Duplicates: 2}
     * and {@code Duplicates: 6} on rows about single messages, so the reader was told the peer
     * had repeated this one message six times. {@code inNetPool.duplicate} and
     * {@code router.duplicateMessageId} keep the lifetime count where it belongs.
     *
     * @param count the validator's running duplicate count, unused - see above
     * @param falsePositive the filter's false-positive rate, 0 or less to omit it
     * @return a {@code " * key: value"} segment per value present, never null and
     *         never carrying a line break
     * @since 0.9.72+
     */
    static String duplicateClause(long count, double falsePositive) {
        return (falsePositive > 0 ? " * False positive rate: " + falsePositive : "");
    }

    /** <p>The longest a rendered log line may run before it wraps. */
    private static final int LOG_LINE_MAX = 100;

    /**
     * <p>Joins a drop phrase and its segments into one row.
     * <p>The pool used to write the phrase, then break to a continuation line, then
     * write the segments - two rendered lines whatever the content. The commonest drop
     * on a live router, an expired TunnelDataMessage, has one duration to report, and
     * the tail line ran 18 characters wide under a 67-character head. Segments go on the
     * head line while they fit inside the column, and only the overflow starts a
     * continuation, breaking between segments and never inside a value.
     *
     * @param phrase the drop phrase from {@link #dropPhrase}, never null
     * @param segments each a {@code " * key: value"} run from {@link #expiryClause} or
     *                 {@link #duplicateClause}, or empty to skip it
     * @return the row, on one line when the segments fit the column
     * @since 0.9.72+
     */
    static String dropRow(String phrase, String... segments) {
        StringBuilder rv = new StringBuilder(phrase);
        int line = phrase.length();
        for (String seg : segments) {
            if (seg == null || seg.length() <= 3) {continue;}
            String body = seg.substring(3);
            if (line + seg.length() > LOG_LINE_MAX) {
                rv.append("\n* ").append(body);
                line = body.length() + 2;
            } else {
                rv.append(" * ").append(body);
                line += seg.length();
            }
        }
        return rv.toString();
    }

    /**
     * <p>The drop as a phrase: what was dropped, who sent it, and what was done about it.
     * <p>The sender is part of the finding, not a detail beside it. A duplicate is a message we
     * have already handled, and the one question a reader can act on is who keeps sending it -
     * the live rows named the class, the id and the expiry and never the peer, so 122 of them in
     * 3h19m reported that a duplicate existed without saying who was responsible for it. The
     * hash is the 6-character base64 form, the only one the console links to a router page.
     * <p>The reason goes in front of the class name and the outcome after the arrow. Duplicate
     * DatabaseStoreMessage from [xxxxxx] -&gt; Dropped reads in one pass and leaves the rest of
     * the column to the values; Dropping duplicate DatabaseStoreMessage -&gt; Already seen spent
     * 14 columns on "Dropping" and then restated "duplicate" as "Already seen", and the row had
     * to put its last value on a second line.
     * <p>
     * Every phrase carries an arrow. A subject followed by {@code * key: value} segments and no
     * arrow never says what happened to the message, and the pool always appends its XOR id and
     * the expiry beside the phrase.
     * <p>
     * The reasons are the fixed set {@link MessageValidator} returns, capitalized by the caller.
     * An unrecognised reason keeps the arrow form - a new reason is reported in full rather than
     * dropped.
     *
     * @param simpleName the message class being dropped
     * @param reason the validator's reason, capitalized
     * @param fromTag the sender as {@code " from [xxxxxx]"}, empty when there is no sender to
     *                name - the caller builds it with {@link #fromTag}
     * @return the phrase naming the drop, the sender and the outcome, never null
     * @since 0.9.72+
     */
    static String dropPhrase(String simpleName, String reason, String fromTag) {
        if (reason.startsWith("Duplicate"))
            return "Duplicate " + simpleName + fromTag + " -> Dropped";
        if (reason.startsWith("Expired"))
            return "Expired " + simpleName + fromTag + " -> Dropped";
        if (reason.startsWith("Expires too far"))
            return simpleName + fromTag + " dated far ahead -> Dropped";
        return "Dropping " + simpleName + fromTag + " -> " + reason;
    }

    /**
     * <p>The sender of a dropped message, as the phrase wants it.
     * <p>Either half of the sender may be missing - the pool is handed an identity by the
     * transport for some messages and only a hash by the garlic path - so both are tried, and a
     * {@link Hash#FAKE_HASH} counts as unknown because that is what the callers pass when they
     * have nothing. The tag is the 6-character base64 form the console linkifier parses; an
     * The tag is the 6-character base64 form the console linkifier parses; an 8-character base32
     * string is read as a lease set and links to an entry that does not exist.
     *
     * @param fromRouter the sender's identity, or null
     * @param fromRouterHash the sender's hash, or null
     * @return {@code " from [xxxxxx]"}, or empty when the sender cannot be named
     * @since 0.9.72+
     */
    static String fromTag(RouterIdentity fromRouter, Hash fromRouterHash) {
        // The hash the caller already holds comes first - taking it from the identity is a
        // SHA-256 over the serialized keys, on a path that runs for every dropped message.
        Hash h = fromRouterHash;
        if (h == null && fromRouter != null) {
            try {
                h = fromRouter.getHash();
            } catch (IllegalStateException e) {
                // An identity read without its keys or certificate has no hash to name, and a
                // log path must not trade a dropped message for an exception.
                h = null;
            }
        }
        return h == null || Hash.FAKE_HASH.equals(h) ? "" : " from [" + h.toShortBase64() + "]";
    }

    /**
     * <p>Handles invalid or duplicate messages by logging, statistics updates,
     * and history recording.
     *
     * @param messageBody the message being dropped
     * @param invalidReason the validator's reason, ASCII, capitalized here for the
     *                      log; containing "expire" counts the drop as expired
     *                      rather than duplicate
     * @param fromRouter the sender's identity, or null if unknown
     * @param fromRouterHash the sender's hash, used when fromRouter is null
     * @param doHistory true to record the drop in the message history
     * @param msgIDBloomXor the XOR applied to the message id for the history entry
     */
    private void handleInvalidMessage(I2NPMessage messageBody, String invalidReason, RouterIdentity fromRouter, Hash fromRouterHash, boolean doHistory, long msgIDBloomXor) {
        // ROOT: the reason is ASCII and dropPhrase() below branches on its
        // capitalised prefix, so the fold has to stay ASCII too - under tr an
        // ASCII 'i' would fold to a dotted İ and match none of those branches.
        String reason = invalidReason.substring(0, 1).toUpperCase(Locale.ROOT) + invalidReason.substring(1);
        long msgID = messageBody.getUniqueId(msgIDBloomXor);
        long exp = messageBody.getMessageExpiration();
        long now = _context.clock().now();
        // The class goes on the first line: this path drops any invalid message,
        // and the line used to claim every one of them was a DbLookupMessage.
        // The name is the class, not toString() - a TunnelGatewayMessage's
        // toString is multi-line and carries the wrapped message's own expiry.
        String name = messageBody.getClass().getSimpleName();
        if (_log.shouldInfo() || _log.shouldWarn()) {
            // The sender's hash is a SHA-256 over the identity, so it is taken only once the
            // row is actually being written.
            // The segments go on the phrase's line while they fit there. The row used
            // to start its second line unconditionally, so the commonest drop on a
            // live router - 258 expired TunnelDataMessages in 21 minutes - wrote 85
            // characters of finding across two lines, the tail 18 wide.
            // An expired message's pool id is the one value here no reader can act on:
            // the finding is how far past its deadline the sender's clock was. Every
            // other reason keeps the id, which is the handle the message-history entry
            // is filed under.
            String line = dropRow(dropPhrase(name, reason, fromTag(fromRouter, fromRouterHash)),
                                  reason.startsWith("Expired") ? "" : " * XOR MsgID: " + msgID,
                                  expiryClause(exp, now),
                                  reason.startsWith("Duplicate") ?
                                  duplicateClause(_context.messageValidator().getDuplicateCount(),
                                                  _context.messageValidator().getFalsePositiveRate())
                                  : "");
            if (_log.shouldInfo()) {
                _log.info(line);
            } else {
                _log.warn(line);
            }
        }
        _context.statManager().addRateData("inNetPool.dropped", 1);
        _context.statManager().addRateData("inNetPool.droppedDbLookupResponseMessage", 1);
        if (!invalidReason.contains("expire")) {
            _context.statManager().addRateData("inNetPool.duplicate", 1);
        }
        if (doHistory) {
            MessageHistory history = _context.messageHistory();
            history.droppedOtherMessage(messageBody, fromRouter != null ? fromRouter.calculateHash() : fromRouterHash);
            history.messageProcessingError(messageBody.getUniqueId(msgIDBloomXor),
                    messageBody.getClass().getSimpleName(), "Duplicate/expired");
        }
    }

    /**
     * <p>Processes DatabaseStoreMessage types by running or queueing corresponding jobs.
     *
     * @param messageBody the DatabaseStoreMessage to process
     * @param fromRouter the sender's identity, or null if unknown
     * @param fromRouterHash the sender's hash
     * @param doHistory whether to record in the message history, currently unused
     * @return always true, a job was run or queued
     */
    private boolean processDatabaseStoreMessage(I2NPMessage messageBody, RouterIdentity fromRouter, Hash fromRouterHash, boolean doHistory) {
        List<OutNetMessage> origMessages = _context.messageRegistry().getOriginalMessages(messageBody);
        HandlerJobBuilder dsmbuilder = _handlerJobBuilders[DatabaseStoreMessage.MESSAGE_TYPE];
        Job dsmjob = dsmbuilder != null ? dsmbuilder.createJob(messageBody, fromRouter, fromRouterHash) : null;
        int sz = origMessages.size();

        if (sz > 0) {
            DatabaseStoreMessage dbsm = (DatabaseStoreMessage) messageBody;
            dbsm.setReceivedAsReply();
            if (dsmjob != null) dsmjob.runJob();
            for (OutNetMessage omsg : origMessages) {
                ReplyJob job = omsg.getOnReplyJob();
                if (job != null) {
                    if (_log.shouldLog(Log.DEBUG)) {
                        _log.debug("Setting a reply job -> " + job + " is scheduled" +
                                   "\n* Original message: " + omsg +
                                   " * Reply MsgID: " + messageBody.getUniqueId() +
                                   " * Class: " + messageBody.getClass().getSimpleName() +
                                   "\n* Full message: " + messageBody);
                    } else if (_log.shouldLog(Log.INFO)) {
                        _log.info(replyJobLine(job, omsg, messageBody, fromRouterHash));
                    }
                    job.setMessage(messageBody);
                    _context.jobQueue().addJob(job);
                }
            }
        } else {
            if (dsmjob != null) {
                _context.jobQueue().addJob(dsmjob);
            }
        }
        if (_log.shouldLog(Log.DEBUG)) {
            _log.debug("Finished processing DeliveryStatusMessage -> Not matching replies" +
                " from router [" +
                (fromRouterHash != null ? fromRouterHash.toShortBase64() : "null") + "]" +
                "\n* Original messages: " + sz + " * Message: " + messageBody);
        }
        return true; // jobFound
    }

    /**
     * <p>The record for scheduling the job that handles the reply to a message we
     * sent: which job, which message we were waiting for, and the reply that
     * arrived.
     * <p>
     * The line written before this one reported "for original message class
     * OutNetMessage" - the class of the registry's wrapper, the same word on every
     * line in the log - instead of the message we had actually sent, and it wrapped
     * the job in parentheses and the job's id in brackets, the one form the console
     * log viewer parses as a hash.
     *
     * @param job the job being scheduled, never null
     * @param original the message we sent, whose reply has arrived, never null
     * @param reply the reply that arrived, never null
     * @param fromRouterHash the peer that sent the reply, never null
     * @return the line to log, on three lines, never null
     * @since 0.9.72+
     */
    static String replyJobLine(Job job, OutNetMessage original, I2NPMessage reply, Hash fromRouterHash) {
        return "Setting a reply job -> " + job + " is scheduled" +
               "\n* Original message: " + original.getMessageType() +
               " * Reply message: " + reply.getClass().getSimpleName() +
               "\n* MsgID: " + reply.getUniqueId() +
               " * From: [" + fromRouterHash.toShortBase64() + ']';
    }

    /**
     * <p>Handles dropping messages that are not matched or handled.
     *
     * @param messageBody the unmatched message being dropped
     * @param fromRouter the sender's identity, or null if unknown
     * @param fromRouterHash the sender's hash, used when fromRouter is null
     * @param doHistory true to record the drop in the message history
     */
    private void handleDroppedUnmatchedMessage(I2NPMessage messageBody, RouterIdentity fromRouter, Hash fromRouterHash, boolean doHistory) {
        MessageHistory history = _context.messageHistory();

        if (doHistory)
            history.droppedOtherMessage(messageBody, fromRouter != null ? fromRouter.calculateHash() : fromRouterHash);

        switch (messageBody.getType()) {
            case DeliveryStatusMessage.MESSAGE_TYPE: {
                long now = _context.clock().now();
                long arr = ((DeliveryStatusMessage) messageBody).getArrival();
                long timeDiff = Math.abs(now - arr);
                if (timeDiff > MAX_DELIVERY_SKEW) {
                    long timeSinceSent = now - arr;
                    if (_log.shouldDebug())
                        _log.debug("Dropped unhandled DeliveryStatus" + messageBody);
                    _context.statManager().addRateData("inNetPool.droppedDeliveryStatusDelay", timeSinceSent);
                }
                break;
            }
            case DatabaseSearchReplyMessage.MESSAGE_TYPE:
                // Normal case, do not log a warning for dropped DSRM
                break;
            case DatabaseLookupMessage.MESSAGE_TYPE:
                if (_log.shouldDebug())
                    _log.debug("Dropping NetDb lookup due to throttling");
                break;
            default:
                if (_log.shouldWarn()) {
                    _log.warn("Message expiring on " + messageBody.getMessageExpiration() +
                        " was not handled by a HandlerJobBuilder -> DROPPING: " + messageBody);
                }
                _context.statManager().addRateData("inNetPool.dropped", 1);
                break;
        }
    }

    /**
     * <p>Handles replies for outbound messages that correspond to this inbound message.
     *
     * @param messageBody inbound message for which replies are handled
     * @return count of original messages replied to
     */
    public int handleReplies(I2NPMessage messageBody) {
        List<OutNetMessage> origMessages = _context.messageRegistry().getOriginalMessages(messageBody);
        int sz = origMessages.size();
        if (sz <= 0)
            return 0;

        for (OutNetMessage omsg : origMessages) {
            ReplyJob job = omsg.getOnReplyJob();
            if (job != null) {
                job.setMessage(messageBody);
                _context.jobQueue().addJob(job);
            }
        }
        return sz;
    }

    /**
     * <p>Shortcut dispatch tunnel gateway message either directly or queued.
     *
     * @param messageBody the tunnel gateway message
     */
    private void shortCircuitTunnelGateway(I2NPMessage messageBody) {
        if (DISPATCH_DIRECT) {
            doShortCircuitTunnelGateway(messageBody);
        } else {
            _pendingGatewayMessages.offer(messageBody);
            _context.statManager().addRateData("inNetPool.gatewayQueueSize", _pendingGatewayMessages.size());
            if (!_dispatchThreaded)
                _context.jobQueue().addJob(_shortCircuitGatewayJob);
        }
    }

    /**
     * <p>Actual direct dispatch of a tunnel gateway message.
     *
     * @param messageBody the tunnel gateway message
     */
    private void doShortCircuitTunnelGateway(I2NPMessage messageBody) {
        _context.tunnelDispatcher().dispatch((TunnelGatewayMessage) messageBody);
    }

    /**
     * <p>Shortcut dispatch tunnel data message either directly or queued.
     *
     * @param messageBody  the tunnel data message
     * @param from         source router hash
     */
    private void shortCircuitTunnelData(I2NPMessage messageBody, Hash from) {
        if (DISPATCH_DIRECT) {
            doShortCircuitTunnelData(messageBody, from);
        } else {
            _pendingDataMessages.offer(new QueuedMessage(messageBody, from));
            _context.statManager().addRateData("inNetPool.dataQueueSize", _pendingDataMessages.size());
            if (!_dispatchThreaded)
                _context.jobQueue().addJob(_shortCircuitDataJob);
        }
    }

    /**
     * <p>Actual direct dispatch of a tunnel data message.
     *
     * @param messageBody  the tunnel data message
     * @param from         source router hash
     */
    private void doShortCircuitTunnelData(I2NPMessage messageBody, Hash from) {
        _context.tunnelDispatcher().dispatch((TunnelDataMessage) messageBody, from);
    }

    /**
     * <p>Render the status of this message pool as HTML.
     * Package-private for use by the router console.
     *
     * @param out the Writer to output HTML to
     */
    @Override
    public void renderStatusHTML(Writer out) {
        // No status rendering in this version
    }

    /**
     * <p>Restart the message pool by shutting down and then starting up again.
     * Clears all queued messages and reinitializes the dispatcher.
     */
    @Override
    public void restart() {
        synchronized (this) {
            shutdown();
        }
        try {
            Thread.sleep(100);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        synchronized (this) {
            startup();
        }
    }

    /**
     * <p>Shutdown the message pool, stopping all dispatchers and clearing queued messages.
     */
    @Override
    public synchronized void shutdown() {
        _alive.set(false);
        if (!DISPATCH_DIRECT) {
            _pendingDataMessages.clear();
            _pendingGatewayMessages.clear();
        }
    }

    /**
     * <p>Startup the message pool and, if configured, start dispatcher threads.
     */
    @Override
    public synchronized void startup() {
        _alive.set(true);
        if (_dispatchThreaded) {
            _context.statManager().createRateStat("pool.dispatchDataTime", "How long a tunnel dispatch takes", "Tunnels",
                    new long[] {RateConstants.ONE_MINUTE});
            _context.statManager().createRateStat("pool.dispatchGatewayTime", "How long a tunnel gateway dispatch takes", "Tunnels",
                    new long[] {RateConstants.ONE_MINUTE});
            I2PThread dataThread = new I2PThread(new TunnelDataDispatcher(), "TunDataDisp");
            dataThread.setDaemon(true);
            dataThread.start();
            I2PThread gatewayThread = new I2PThread(new TunnelGatewayDispatcher(), "TunGWDisp");
            gatewayThread.setDaemon(true);
            gatewayThread.start();
        }
    }

    /**
     * <p>Job to sequentially dispatch all queued tunnel data messages.
     * Only used when dispatch not direct and not threaded.
     */
    private class SharedShortCircuitDataJob extends JobImpl {
        /**
         * <p>Builds the shared data handling job.
         *
         * @param ctx the router context
         */
        public SharedShortCircuitDataJob(RouterContext ctx) { super(ctx); }

        @Override
        public String getName() { return "Dispatch Tunnel Participant Message"; }

        @Override
        public void runJob() {
            QueuedMessage qm = _pendingDataMessages.poll();
            if (qm != null)
                doShortCircuitTunnelData(qm.message, qm.from);
            if (!_pendingDataMessages.isEmpty())
                getContext().jobQueue().addJob(this);
        }
    }

    /**
     * <p>Job to sequentially dispatch all queued tunnel gateway messages.
     * Only used when dispatch not direct and not threaded.
     */
    private class SharedShortCircuitGatewayJob extends JobImpl {
        /**
         * <p>Builds the shared gateway handling job.
         *
         * @param ctx the router context
         */
        public SharedShortCircuitGatewayJob(RouterContext ctx) { super(ctx); }

        @Override
        public String getName() { return "Dispatch Tunnel Gateway Message"; }

        @Override
        public void runJob() {
            I2NPMessage msg = _pendingGatewayMessages.poll();
            if (msg != null)
                doShortCircuitTunnelGateway(msg);
            if (!_pendingGatewayMessages.isEmpty())
                getContext().jobQueue().addJob(this);
        }
    }

    /**
     * <p>Dispatcher thread that consumes queued tunnel gateway messages.
     * Only used when dispatchThreaded == true.
     */
    private class TunnelGatewayDispatcher implements Runnable {
        /** <p>Dispatches messages arriving at a tunnel gateway. */
        private TunnelGatewayDispatcher() {}
        @Override
        public void run() {
            while (_alive.get()) {
                try {
                    I2NPMessage msg = _pendingGatewayMessages.take(); // blocks until available
                    long before = _context.clock().now();
                    doShortCircuitTunnelGateway(msg);
                    long elapsed = _context.clock().now() - before;
                    _context.statManager().addRateData("pool.dispatchGatewayTime", elapsed);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    if (!_alive.get())
                        break;
                } catch (RuntimeException e) {
                    if (_log.shouldLog(Log.CRIT))
                        _log.log(Log.CRIT, "Error in the Tunnel Gateway Dispatcher", e);
                }
            }
        }
    }

    /**
     * <p>Dispatcher thread that consumes queued tunnel data messages.
     * Only used when dispatchThreaded == true.
     */
    private class TunnelDataDispatcher implements Runnable {
        /** <p>Dispatches messages arriving for a tunnel client. */
        private TunnelDataDispatcher() {}
        @Override
        public void run() {
            while (_alive.get()) {
                try {
                    QueuedMessage qm = _pendingDataMessages.take(); // blocks until available
                    long before = _context.clock().now();
                    doShortCircuitTunnelData(qm.message, qm.from);
                    long elapsed = _context.clock().now() - before;
                    _context.statManager().addRateData("pool.dispatchDataTime", elapsed);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    if (!_alive.get())
                        break;
                } catch (RuntimeException e) {
                    if (_log.shouldLog(Log.CRIT))
                        _log.log(Log.CRIT, "Error in the Tunnel Data Dispatcher", e);
                }
            }
        }
    }
}

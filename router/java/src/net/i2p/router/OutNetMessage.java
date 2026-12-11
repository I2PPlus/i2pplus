package net.i2p.router;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.util.CDPQEntry;
import net.i2p.util.Log;

/**
 * <p>Wrap up an outbound I2NP message, along with the information associated with its
 * delivery and jobs to be fired off if particular events occur.
 */
public class OutNetMessage implements CDPQEntry {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>The peer the message goes to. */
    private final RouterInfo _target;
    /** <p>The message to send. */
    private final I2NPMessage _message;
    /** <p>Type id of the message. */
    private final int _messageTypeId;
    /** <p>Cached message ID, for use after we discard the message. */
    private final long _messageId;
    /** <p>Size of the message, in bytes. */
    private final int _messageSize;
    /** <p>Send priority of the message. */
    private final int _priority;
    /** <p>When the message is too old to send. */
    private final long _expiration;
    /** <p>Job run after a successful send. */
    private Job _onSend;
    /** <p>Job run after a failed send. */
    private Job _onFailedSend;
    /** <p>Job run when the reply arrives. */
    private ReplyJob _onReply;
    /** <p>Job run when the reply fails. */
    private Job _onFailedReply;
    /** <p>Selector matching the expected reply. */
    private MessageSelector _replySelector;
    /**
     * <p>The transports that failed to deliver this message. Copy-on-write, since
     * the list is read - and formatted into log messages - on the send path of
     * every transport while another transport may be recording a failure of its
     * own at the same time.
     */
    private List<String> _failedTransports;
    /** <p>When the send started, 0 until sent. */
    private long _sendBegin;
    /** <p>When the message was created. */
    private long _created;
    /** <p>When the message entered the send pool. */
    private long _enqueueTime;
    /** <p>When the transport took the message. */
    private long _transportQueued;
    /** <p>Sequence id used to match the reply. */
    private long _seqNum;
    /** <p>True to record the send timing. */
    private final boolean _shouldTimestamp;
    /** <p>For debugging, maps each event name to a timestamp (e.g. "begin sending", "handleOutbound", etc). */
    private HashMap<String, Long> _timestamps;
    /**
     * <p>Contains a list of timestamp event names in the order they were fired
     * (some JVMs have less than 10ms resolution, so the Long above doesn't guarantee order).
     */
    private List<String> _timestampOrder;

    /**
     * <p>Priorities, higher is higher priority.
     * Lowest priority.
     *
     * @since 0.9.3
     */
    public static final int PRIORITY_LOWEST = 100;
    /** <p>Medium priority. */
    public static final int PRIORITY_MEDIUM = 400;
    /** <p>Highest priority. */
    public static final int PRIORITY_HIGHEST = 1000;
    /** <p>Build reply priority. */
    public static final int PRIORITY_BUILD_REPLY = 300;
    /** <p>Exploratory priority. */
    public static final int PRIORITY_EXPLORATORY = 455;
    /** <p>Participating priority. */
    public static final int PRIORITY_PARTICIPATING = 200;
    /** <p>My build request priority. */
    public static final int PRIORITY_MY_BUILD_REQUEST = 500;
    /** <p>My data priority. */
    public static final int PRIORITY_MY_DATA = PRIORITY_HIGHEST;
    /** <p>My netdb lookup priority. */
    public static final int PRIORITY_MY_NETDB_LOOKUP = PRIORITY_HIGHEST;
    /** <p>My netdb store low priority. */
    public static final int PRIORITY_MY_NETDB_STORE_LOW = 250;
    /** <p>My netdb store priority. */
    public static final int PRIORITY_MY_NETDB_STORE = PRIORITY_HIGHEST;
    /** <p>Netdb explore priority. */
    public static final int PRIORITY_NETDB_EXPLORE = PRIORITY_LOWEST;
    /** <p>Netdb flood priority. */
    public static final int PRIORITY_NETDB_FLOOD = PRIORITY_HIGHEST;
    /** <p>Netdb harvest priority. */
    public static final int PRIORITY_NETDB_HARVEST = PRIORITY_LOWEST;
    /** <p>Netdb reply priority. */
    public static final int PRIORITY_NETDB_REPLY = 300;
    /** <p>His build request priority. */
    public static final int PRIORITY_HIS_BUILD_REQUEST = 300;
    /** <p>His netdb store priority. */
    public static final int PRIORITY_HIS_NETDB_STORE = 200;

    /**
     * <p>Null msg and target, zero expiration (used in OutboundMessageRegistry only).
     *
     * @param context the router context
     * @since 0.9.9
     */
    public OutNetMessage(RouterContext context) {this(context, null, 0, -1, null);}

    /**
     * <p>Standard constructor.
     *
     * @param context the router context
     * @param msg generally non-null
     * @param expiration the expiration time
     * @param priority the send priority; higher is sent sooner, 100
     * (PRIORITY_LOWEST) through 1000 (PRIORITY_HIGHEST)
     * @param target generally non-null
     * @since 0.9.9
     */
    public OutNetMessage(RouterContext context, I2NPMessage msg, long expiration, int priority, RouterInfo target) {
        _context = context;
        _message = msg;
        if (msg != null) {
            _messageTypeId = msg.getType();
            _messageId = msg.getUniqueId();
            _messageSize = _message.getMessageSize();
        } else {
            _messageTypeId = 0;
            _messageId = 0;
            _messageSize = 0;
        }
        _priority = priority;
        _expiration = expiration;
        _target = target;

        _created = context.clock().now();
        Log log = context.logManager().getLog(OutNetMessage.class);
        _shouldTimestamp = log.shouldInfo();
        if (_shouldTimestamp) {timestamp("Created");}
    }

    /**
     * <p>Stamp the message's progress.
     * Only useful if log level is INFO or DEBUG.
     *
     * @param eventName the label this stamp is filed under; reusing a name overwrites its
     * earlier time and appends a duplicate to the order list
     */
    public void timestamp(String eventName) {
        if (_shouldTimestamp) {
            // only timestamp if we are debugging
            long now = _context.clock().now();
            synchronized (this) {
                locked_initTimestamps();
                _timestamps.put(eventName, Long.valueOf(now));
                _timestampOrder.add(eventName);
            }
        }
    }

    /** <p>Stamps the message's timing fields. */
    private void locked_initTimestamps() {
        if (_timestamps == null) {
            _timestamps = new HashMap<>(8);
            _timestampOrder = new ArrayList<>(8);
        }
    }

    /**
     * <p>Specifies the router to which the message should be delivered.
     * Generally non-null but may be null in special cases.
     *
     * @return the target router
     */
    public RouterInfo getTarget() {return _target;}

    /**
     * <p>Specifies the message to be sent.
     * Generally non-null but may be null in special cases.
     *
     * @return the I2NP message to be sent, or null for the registry-only placeholder, in which
     *         case the message type, ID and size are all zero
     */
    public I2NPMessage getMessage() {return _message;}

    /**
     * <p>For debugging only.
     *
     * @return the simple class name
     */
    public String getMessageType() {
        return _message != null ? _message.getClass().getSimpleName() : "null";
    }

    /**
     * <p>Message type ID.
     *
     * @return the type id, 0 to 31
     */
    public int getMessageTypeId() {return _messageTypeId;}
    /**
     * <p>Message ID.
     *
     * @return the id to match the reply with
     */
    public long getMessageId() {return _messageId;}

    /**
     * <p>How large the message is, including the full 16 byte header.
     * Transports with different header sizes should adjust.
     *
     * @return the message size
     */
    public int getMessageSize() {
        return _messageSize;
    }

    /**
     * <p>Copies the message data to outbuffer.
     * Used only by VM Comm System.
     *
     * @param outBuffer the buffer to copy to
     * @return the length, or -1 if message is null
     */
    public int getMessageData(byte[] outBuffer) {
        if (_message == null) {
            return -1;
        } else {
            return _message.toByteArray(outBuffer);
        }
    }

    /**
     * <p>Specify the priority of the message, where higher numbers are higher
     * priority.  Higher priority messages should be delivered before lower
     * priority ones, though some algorithm may be used to avoid starvation.
     *
     * @return the delivery priority, one of the {@code PRIORITY_} constants, where higher
     *         numbers are delivered first
     */
    public int getPriority() {return _priority;}

    /**
     * <p>Specify the # ms since the epoch after which if the message has not been
     * sent the OnFailedSend job should be fired and the message should be
     * removed from the pool.  If the message has already been sent, this
     * expiration is ignored and the expiration from the ReplySelector is used.
     *
     * @return the expiration time
     */
    public long getExpiration() {return _expiration;}

    /**
     * <p>After the message is successfully passed to the router specified, the
     * given job is enqueued.
     *
     * @return the onSend job
     */
    public Job getOnSendJob() {return _onSend;}
    /**
     * <p>The job enqueued when the message is sent.
     *
     * @param job the onSend job
     */
    public void setOnSendJob(Job job) {_onSend = job;}

    /**
     * <p>If the router could not be reached or the expiration passed, this job
     * is enqueued.
     *
     * @return the onFailedSend job
     */
    public Job getOnFailedSendJob() {return _onFailedSend;}
    /**
     * <p>The job enqueued when the message cannot be sent.
     *
     * @param job the onFailedSend job
     */
    public void setOnFailedSendJob(Job job) {_onFailedSend = job;}

    /**
     * <p>If the MessageSelector detects a reply, this job is enqueued.
     *
     * @return the onReply job
     */
    public ReplyJob getOnReplyJob() {return _onReply;}
    /**
     * <p>The job enqueued when a reply is detected.
     *
     * @param job the onReply job
     */
    public void setOnReplyJob(ReplyJob job) {_onReply = job;}

    /**
     * <p>If the Message selector is specified but it doesn't find a reply before
     * its expiration passes, this job is enqueued.
     *
     * @return the onFailedReply job
     */
    public Job getOnFailedReplyJob() {return _onFailedReply;}
    /**
     * <p>The job enqueued when no reply arrives before expiration.
     *
     * @param job the onFailedReply job
     */
    public void setOnFailedReplyJob(Job job) {_onFailedReply = job;}

    /**
     * <p>Defines a MessageSelector to find a reply to this message.
     *
     * @return the reply selector
     */
    public MessageSelector getReplySelector() {return _replySelector;}
    /**
     * <p>The selector used to find a reply to this message.
     *
     * @param selector the reply selector
     */
    public void setReplySelector(MessageSelector selector) {_replySelector = selector;}

    /**
     * <p>Record a transport that failed to deliver this message, and return how many
     * transports had already failed.
     *
     * @param transportStyle the transport that failed
     * @return the number of previously failed transports
     */
    public synchronized int transportFailed(String transportStyle) {
        int rv;
        if (_failedTransports == null) {
            _failedTransports = new CopyOnWriteArrayList<>();
            rv = 0;
        } else {rv = _failedTransports.size();}
        _failedTransports.add(transportStyle);
        return rv;
    }

    /**
     * <p>Number of transports that have failed to deliver this message.
     *
     * @return the number of failed transports
     * @since 0.9.55
     */
    public synchronized int getFailedTransportCount() {
        return (_failedTransports == null ? 0 : _failedTransports.size());
    }

    /**
     * <p>The transports that have failed to deliver this message.
     * <p>
     * As of 0.9.55, changed from a Set to a List. The list is safe to iterate,
     * format or query while another thread records another failure; what an
     * iteration sees is a snapshot of the failures recorded so far.
     *
     * @return the list of failed transports
     */
    public synchronized List<String> getFailedTransports() {
        return (_failedTransports == null ? Collections.<String>emptyList() : _failedTransports);
    }

    /**
     * <p>When the sending process began.
     *
     * @return the time, in epoch ms
     */
    public long getSendBegin() {return _sendBegin;}

    /** <p>Record the time the send process began. */
    public void beginSend() {_sendBegin = _context.clock().now();}

    /**
     * <p>Creation time.
     *
     * @return the time, in epoch ms
     */
    public long getCreated() {return _created;}

    /** <p>Reset creation time for dispatch age tracking on requeue. */
    public void resetCreatedTime() {_created = _context.clock().now();}

    /**
     * <p>How long the message has existed.
     *
     * @return the age, in ms
     */
    public long getLifetime() {return _context.clock().now() - _created;}

    /**
     * <p>How long the send has been under way.
     *
     * @return the elapsed time, in ms
     */
    public long getSendTime() {return _context.clock().now() - _sendBegin;}

    /**
     * <p>The enqueue time, used by the CDQ.
     *
     * @param now the enqueue time
     * @since 0.9.3
     */
    public void setEnqueueTime(long now) {_enqueueTime = now;}

    /**
     * <p>The enqueue time, used by the CDQ.
     *
     * @return the enqueue time
     * @since 0.9.3
     */
    public long getEnqueueTime() {return _enqueueTime;}

    /**
     * <p>When the message entered the transport queue (set by transport send()).
     * @param now the queue time
     */
    public void setTransportQueued(long now) {_transportQueued = now;}

    /**
     * <p>When the transport took the message.
     *
     * @return the time, in epoch ms
     */
    public long getTransportQueued() {return _transportQueued;}

    /**
     * <p>For CDQ.
     *
     * @since 0.9.3
     */
    public void drop() {
        // This is essentially what TransportImpl.afterSend(this, false) does
        // but we don't have a ref to the Transport.
        // No requeue with other transport allowed.
        if (_onFailedSend != null) {_context.jobQueue().addJob(_onFailedSend);}
        if (_onFailedReply != null) {_context.jobQueue().addJob(_onFailedReply);}
        if (_replySelector != null) {_context.messageRegistry().unregisterPending(this);}
        discardData();
        // we want this stat to reflect the lag
        _context.statManager().addRateData("transport.sendProcessingTime", _context.clock().now() - _enqueueTime);
    }

    /**
     * <p>The sequence number, used by the CDPQ.
     *
     * @param num the sequence number
     * @since 0.9.3
     */
    public void setSeqNum(long num) {_seqNum = num;}

    /**
     * <p>The sequence number, used by the CDPQ.
     *
     * @return the seq num
     * @since 0.9.3
     */
    public long getSeqNum() {return _seqNum;}

    /**
     * <p>We've done what we need to do with the data from this message, though
     * we may keep the object around for a while to use its ID, jobs, etc.
     */
    public void discardData() { /* No-op - data is not held separately in this implementation */ }

    /**
     * <p>String representation of this message for debugging.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(256);
        buf.append("\n* Contents: OutNetMessage").append(" [Priority: ").append(_priority).append("] ");
        if (_message == null) {buf.append("*no message*");}
        else {
            buf.append("with ").append(_messageSize).append(" byte ");
            buf.append(getMessageType());
            buf.append(" (MsgID ").append(_messageId).append(")");
        }
        if (_failedTransports != null) {
            buf.append("\n* Delivery failure on transports ").append(_failedTransports);
        }
        if (_target == null) {buf.append(" (null target)");}
        if (_onReply != null) {buf.append(" with onReply ").append(_onReply);}
        if (_onSend != null) {buf.append("; with onSend ").append(_onSend);}
        if (_onFailedReply != null) {buf.append("; with onFailedReply ").append(_onFailedReply);}
        if (_onFailedSend != null) {buf.append("; with onFailedSend ").append(_onFailedSend);}
        buf.append("\n* Expires: ").append(new Date(_expiration));
        if (_timestamps != null && _timestampOrder != null) {renderTimestamps(buf);}
        return buf.toString();
    }

    /**
     * <p>Only useful if log level is INFO or DEBUG;
     * {@link #locked_initTimestamps()} must have been called previously.
     *
     * @param buf the builder the timestamp lines are appended to
     */
    private void renderTimestamps(StringBuilder buf) {
        synchronized (this) {
            long lastWhen = -1;
            if (_timestampOrder.size() > 1) {buf.append("\nTimestamps: ");}
            else {buf.append("\n* Time: ");}
            for (int i = 0; i < _timestampOrder.size(); i++) {
                String name = _timestampOrder.get(i);
                Long when = _timestamps.get(name);
                if (_timestampOrder.size() > 1) {buf.append("\n* ");}
                buf.append(name);
                buf.append(": ").append(new Date(when.longValue()));
                long diff = when.longValue() - lastWhen;
                buf.append(" (");
                if ((lastWhen > 0) && (diff > 500)) {buf.append("**");}
                if (lastWhen > 0) {buf.append(diff);}
                else {buf.append(0);}
                buf.append ("ms ago)");
                lastWhen = when.longValue();
            }
        }
    }

}

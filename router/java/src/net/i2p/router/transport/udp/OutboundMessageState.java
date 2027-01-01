package net.i2p.router.transport.udp;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.router.OutNetMessage;
import net.i2p.router.transport.udp.PacketBuilder2.Fragment;
import net.i2p.router.util.CDPQEntry;
import net.i2p.util.Log;

/**
 * <p>Maintain the outbound fragmentation for resending, for a single message.
 * <p>
 * All methods are thread-safe.
 */
class OutboundMessageState implements CDPQEntry {
    /**
     * <p>Counts fragments the send window had no room for, so the path stays
     * measurable now that the per-fragment line is debug detail. Registered by
     * {@link OutboundMessageFragments} beside the other outbound send stats.
     */
    static final String STAT_FRAGMENT_SKIPPED = "udp.sendWindowFragmentSkipped";

    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the outbound message state. */
    private final Log _log;
    /** <p>May be null if we are part of the establishment. */
    private final OutNetMessage _message;
    /** <p>The message being tracked. */
    private final I2NPMessage _i2npMessage;
    /** <p>Will be null, unless we are part of the establishment. */
    private final PeerState _peer;
    /** <p>When the message expires. */
    private final long _expiration;
    /** <p>The message bytes prepared for sending. */
    private final byte[] _messageBuf;
    /** <p>Fixed fragment size across the message. */
    private final int _fragmentSize;
    /** <p>Bitmask, 0 if acked, all 0 = complete. */
    private long _fragmentAcks;
    /** <p>Fragments the message was split into. */
    private final int _numFragments;
    /** <p>Sends for each fragment, or null if only one fragment. */
    private final byte[] _fragmentSends;
    /** <p>When the message sending started. */
    private final long _startedOn;
    /** <p>Time of first fragment send (for network RTT measurement, excludes queue time). */
    private volatile long _firstSendTime;
    /** <p>Times the message has been pushed. */
    private int _pushCount;
    /** <p>Most sends of the message allowed. */
    private int _maxSends;
    /**
     * <p>When the message was last enqueued, tracked here since the
     * message itself is null for injections.
     */
    private volatile long _enqueueTime;
    /** <p>Sequence number of the message. */
    private volatile long _seqNum;
    /** <p>How many bytes {@link #push(List)} is allowed to send. */
    private int _allowedSendBytes;
    /** <p>Nacks received for the fragments. */
    private final AtomicInteger _nacks = new AtomicInteger();
    /**
     * <p>Largest message body SSU will carry, in bytes; larger ones are rejected.
     */
    public static final int MAX_MSG_SIZE = 32 * 1024;
    /** <p>Configurable message expiration. Default 60s, adjusted by Tuner under load. */
    private static volatile long _messageExpiration = 60*1000L;

    /**
     * <p>How long an outbound SSU message stays in flight before it is dropped.
     * @return the duration in ms, 5000-300000, 60000 unless the Tuner changed it
     * @since 0.9.70+
     */
    public static long getMessageExpiration() { return _messageExpiration; }

    /**
     * <p>The outbound message expiration, called by Tuner.
     * @param ms expiration in ms, clamped to [5000, 300000]
     * @since 0.9.70+
     */
    public static void setMessageExpiration(long ms) {
        _messageExpiration = Math.max(5000L, Math.min(300000L, ms));
    }

    /**
     * <p>"injected" message from the establisher.
     * <p>
     * Called from {@link UDPTransport}.
     * @param context the router context supplying the clock and bandwidth manager
     * @param msg the message to fragment and send
     * @param peer the peer the message is destined for
     * @throws IllegalArgumentException if too big or if msg or peer is null
     */
    public OutboundMessageState(I2PAppContext context, I2NPMessage msg, PeerState peer) {
        this(context, null, msg, peer);
    }

    /**
     * <p>Normal constructor.
     * <p>
     * Called from {@link OutboundMessageFragments}.
     * @param context the router context supplying the clock and bandwidth manager
     * @param m the outbound message carrying the payload and its send options
     * @param peer the peer the message is destined for
     * @throws IllegalArgumentException if too big or if msg or peer is null
     */
    public OutboundMessageState(I2PAppContext context, OutNetMessage m, PeerState peer) {
        this(context, m, m.getMessage(), peer);
    }

    /**
     * <p>Fragments the given message for transmission.
     *
     * @param context the application context
     * @param m null if msg is "injected"
     * @param msg the message to fragment
     * @param peer the peer the message is being sent to
     * @throws IllegalArgumentException if too big or if msg or peer is null
     */
    private OutboundMessageState(I2PAppContext context, OutNetMessage m, I2NPMessage msg, PeerState peer) {
        if (msg == null || peer == null)
            throw new IllegalArgumentException();
        _context = context;
        _log = _context.logManager().getLog(OutboundMessageState.class);
        _message = m;
        _i2npMessage = msg;
        _peer = peer;
        _startedOn = _context.clock().now();
        _expiration = _startedOn + _messageExpiration;

        // now "fragment" it
        int totalSize = _i2npMessage.getMessageSize() - 7;  // NTCP2 style, 9 byte header
        if (totalSize > MAX_MSG_SIZE)
            throw new IllegalArgumentException("Size too large! " + totalSize);
        _messageBuf = new byte[totalSize];
        _i2npMessage.toRawByteArrayNTCP2(_messageBuf, 0);  // NTCP2 style, 9 byte header
        _fragmentSize = _peer.fragmentSize();
        // SSU2 first frag can be 5 bytes bigger
        int first = _fragmentSize;
        first += SSU2Util.DATA_FOLLOWON_EXTRA_SIZE;
        int numFragments = 1;
        if (first < totalSize) {
            numFragments += (totalSize - first) / _fragmentSize;
            if (first + ((numFragments - 1) * _fragmentSize) < totalSize)
                numFragments++;
        }
        // This should never happen: the smallest SSU2 fragment is 1212 bytes at the
        // smallest MTU this transport uses, and 32 of them exceed the 32KB cap
        if (numFragments > InboundMessageState.MAX_FRAGMENTS)
            throw new IllegalArgumentException("Fragmenting a " + totalSize + " message into " + numFragments + " fragments - too many!");
        _numFragments = numFragments;
        // all 1's where we care
        _fragmentAcks = _numFragments < 64 ? mask(_numFragments) - 1L : -1L;
        _fragmentSends = (numFragments > 1) ? new byte[numFragments] : null;
    }

    /**
     * <p>The SSU version of the peer this message is being sent to.
     * @return the peer's SSU version, 2 to 4
     * @since 0.9.54
     */
    public int getVersion() { return _peer.getVersion(); }

    /**
     * <p>Bit mask for the given fragment index.
     *
     * @param fragment 0-63
     * @return a long with bit {@code fragment} set
     */
    private static long mask(int fragment) {
        return 1L << fragment;
    }

    /**
     * <p>The message.
     * @return the OutNetMessage this state tracks
     */
    public OutNetMessage getMessage() { return _message; }

    /**
     * <p>The message ID.
     * @return the unique ID of the I2NP message being tracked
     */
    public long getMessageId() { return _i2npMessage.getUniqueId(); }

    /**
     * <p>Increment and return the NACK count.
     * @return new value
     * @since 0.9.49
     */
    public int incrementNACKs() { return _nacks.incrementAndGet(); }

    /**
     * <p>The NACK count.
     * @return the nacks received since the last ACK
     * @since 0.9.49
     */
    public int getNACKs() { return _nacks.get(); }

    /**
     * <p>Reset the NACK counter to zero, so the retransmission accounting for this
     * message starts over from the next ACK.
     *
     * @since 0.9.49
     */
    public void clearNACKs() { _nacks.set(0); }

    /**
     * <p>The peer.
     * @return the PeerState the message was sent to
     */
    public PeerState getPeer() { return _peer; }

    /**
     * <p>Whether the message has expired.
     * @return true if the expiration is before the current time
     */
    public boolean isExpired() {
        return _expiration < _context.clock().now();
    }

    /**
     * <p>Whether the message has expired at the given time.
     * @param now the current time in milliseconds since the epoch to test against
     * @return true if the expiration is before the given time
     * @since 0.9.38
     */
    public boolean isExpired(long now) {
        return _expiration < now;
    }

    /**
     * <p>Whether all fragments have been acked.
     * @return true when the ack bitmask has no bits left set
     */
    public synchronized boolean isComplete() {
        return _fragmentAcks == 0;
    }

    /**
     * <p>The total size of the fragments that have not yet been acked, counting the
     * packet overhead of each fragment needing to be sent.
     * @return the unacked size
     */
    public synchronized int getUnackedSize() {
        int rv = 0;
        if (isComplete())
            return rv;
        int lastSize = _messageBuf.length % _fragmentSize;
        if (lastSize == 0)
            lastSize = _fragmentSize;
        int overhead = _peer.fragmentOverhead();
        for (int i = 0; i < _numFragments; i++) {
            if (needsSending(i)) {
                if (i + 1 == _numFragments)
                    rv += lastSize;
                else
                    rv += _fragmentSize;
                rv += overhead;
            }
        }
        return rv;
    }

    /**
     * <p>How many fragments of the message still need an ack.
     * @return 0 when the message is complete, otherwise 1 to the fragment count
     * @since 0.9.49
     */
    public synchronized int getUnackedFragments() {
        if (isComplete())
            return 0;
        if (_numFragments == 1)
            return 1;
        int rv = 0;
        for (int i = 0; i < _numFragments; i++) {
            if (needsSending(i))
                rv++;
        }
        return rv;
    }

    /**
     * <p>Is any fragment unsent?
     *
     * @return whether unsent fragments is present
     * @since 0.9.49
     */
    public synchronized boolean hasUnsentFragments() {
        if (isComplete())
            return false;
        if (_numFragments == 1)
            return _maxSends == 0;
        for (int i = _numFragments - 1; i >= 0; i--) {
            if (_fragmentSends[i] == 0)
                return true;
        }
        return false;
    }

    /**
     * <p>The min send count of unacked fragments.
     * Only call if not complete and _numFragments greater than 1.
     * Caller must synch.
     *
     * @return the min send count
     * @since 0.9.49
     */
    private int getMinSendCount() {
        int rv = 127;
        for (int i = 0; i < _numFragments; i++) {
            if (needsSending(i)) {
                int count = _fragmentSends[i];
                if (count < rv)
                    rv = count;
            }
        }
        return rv;
    }

    /**
     * <p>
     * The minimum number of bytes we can send, which is the smallest unacked fragment we will send next.
     * Includes packet overhead.
     *
     * @return 0 to total size
     * @since 0.9.49
     */
    public synchronized int getMinSendSize() {
        if (isComplete())
            return 0;
        int overhead = _peer.fragmentOverhead();
        if (_numFragments == 1)
            return _messageBuf.length + overhead;
        if (_pushCount == 0)
            return fragmentSize(_numFragments - 1) + overhead;
        int minSendCount = getMinSendCount();
        int rv = _fragmentSize;
        for (int i = 0; i < _numFragments; i++) {
            if (needsSending(i) && _fragmentSends[i] == minSendCount) {
                int sz = fragmentSize(i) + overhead;
                if (sz < rv) {
                    rv = sz;
                }
            }
        }
        return rv;
    }

    /**
     * <p>How many bytes we can send under the max given.
     * Side effect: if applicable, amount to send will be saved for the push() call.
     * Note: With multiple fragments, this will allocate only the fragments with the lowest push count.
     * Example: If push counts are 1 1 1 0 0, this will only return the size of the last two fragments,
     * even if any of the first three need to be retransmitted.
     * Includes packet overhead.
     *
     * @param max the maximum number of bytes we can send, including packet overhead
     * @return 0 to max bytes
     * @since 0.9.49
     */
    public synchronized int getSendSize(int max) {
        if (isComplete())
            return 0;
        int overhead = _peer.fragmentOverhead();
        if (_numFragments == 1) {
            int rv = _messageBuf.length + overhead;
            return rv <= max ? rv : 0;
        }
        // find the fragments we've sent the least
        int minSendCount = getMinSendCount();
        // Allow only the fragments we've sent the least
        int rv = 0;
        // see below for why we go in reverse order
        for (int i = _numFragments - 1; i >= 0; i--) {
            if (needsSending(i) && _fragmentSends[i] == minSendCount) {
                int sz = fragmentSize(i) + overhead;
                int tot = rv + sz;
                if (tot <= max) {
                    rv = tot;
                } else {
                    _context.statManager().addRateData(STAT_FRAGMENT_SKIPPED, 1);
                    if (_log.shouldDebug())
                        _log.debug(sendWindowSkipLine(i, _numFragments, getMessageId(), max - rv, sz));
                }
            }
        }
        if (rv > 0)
            _allowedSendBytes = rv;
        return rv;
    }

    /**
     * <p>The line for a fragment the send window had no room for this pass.
     * <p>The line ran at info once per fragment per pass - 28,731 records in an
     * 18-minute ring, the largest producer left at the default level - and
     * reported only the room that was left, not the size that did not fit in it,
     * so the reader could not tell a window a few bytes short from one nowhere
     * near the fragment. Running out of window is ordinary flow control, not an
     * event, so the line goes to debug and the aggregate stays in the required
     * stat {@code udp.sendWindowFragmentSkipped}.
     *
     * @param fragment the zero-based index of the fragment held back
     * @param numFragments fragments the message was split into
     * @param msgId the message id, for matching up with the ACK records
     * @param roomLeft bytes still available in the window when the fragment was
     *                 considered
     * @param fragmentSize the fragment's size including the per-fragment overhead
     * @return the line to log
     * @since 0.9.72+
     */
    static String sendWindowSkipLine(int fragment, int numFragments, long msgId,
                                     int roomLeft, int fragmentSize) {
        return Log.packRow("Skipping a fragment -> No room left in the send window",
                           Arrays.asList("Fragment: " + (fragment + 1) + " of " + numFragments,
                                         "Room left: " + roomLeft + " bytes",
                                         "Fragment size: " + fragmentSize + " bytes",
                                         "MsgID: " + msgId));
    }

    /**
     * <p>Whether the fragment has not been ACKed.
     * @param fragment the zero-based fragment number to test
     * @return true if the fragment has not been ACKed
     */
    public synchronized boolean needsSending(int fragment) {
        return (_fragmentAcks & mask(fragment)) != 0;
    }

    /**
     * <p>The lifetime.
     * @return ms elapsed since the message was created
     */
    public long getLifetime() { return _context.clock().now() - _startedOn; }

    /**
     * <p>When this message was created, for computing lifetime without a repeated
     * clock read in hot loops.
     *
     * @return the creation time (ms since epoch)
     * @since 0.9.70+
     */
    public long getStartedOn() { return _startedOn; }

    /**
     * <p>Network RTT: time since first fragment was sent (excludes queue time).
     * Falls back to total lifetime if message hasn't been sent yet.
     *
     * @return the send lifetime
     * @since 0.9.70+
     */
    public long getSendLifetime() {
        if (_firstSendTime == 0) return getLifetime();
        return _context.clock().now() - _firstSendTime;
    }

    /**
     * <p>Ack all the fragments in the ack list.
     *
     * @param bitfield the ACK bitfield received from the peer, marking the fragments it holds
     * @return true if the message was completely ACKed
     */
    public synchronized boolean acked(ACKBitfield bitfield) {
        // stupid brute force, but the cardinality should be trivial
        int highest = bitfield.highestReceived();
        for (int i = 0; i <= highest && i < _numFragments; i++) {
            if (bitfield.received(i))
                _fragmentAcks &= ~mask(i);
        }
        return isComplete();
    }

    /**
     * <p>Ack this fragment number.
     * For SSU 2 only.
     *
     * @param fragmentNum the zero-based fragment number to clear, ignored when
     *                    outside the range of fragments in this message
     * @return true if the message was completely ACKed
     * @since 0.9.54
     */
    public synchronized boolean acked(int fragmentNum) {
        if (fragmentNum < 0 || fragmentNum >= _numFragments) {return isComplete();}
        _fragmentAcks &= ~mask(fragmentNum);
        return isComplete();
    }

    /**
     * <p>The max number of sends for any fragment.
     * As of 0.9.49, may be less than {@link #getPushCount()} if we pushed only some fragments.
     * @return the max sends
     */
    public synchronized int getMaxSends() { return _maxSends; }

    /**
     * <p>The number of times we've pushed some fragments.
     * As of 0.9.49, may be greater than {@link #getMaxSends()} if we pushed only some fragments.
     * @return the push count
     */
    public synchronized int getPushCount() { return _pushCount; }

    /**
     * <p>Add fragments up to the number of bytes allowed by setAllowedSendBytes()
     * Side effects: Clears setAllowedSendBytes. Increments pushCount. Increments maxSends if applicable.
     * Note: With multiple fragments, this will send only the fragments with the lowest push count.
     * Example: If push counts are 1 1 1 0 0, this will only send the last two fragments,
     * even if any of the first three need to be retransmitted.
     *
     * @param toSend list the added fragments are appended to
     * @return the number of Fragments added
     * @since 0.9.49
     */
    public synchronized int push(List<Fragment> toSend) {
        int rv = 0;
        if (_allowedSendBytes <= 0 || _numFragments == 1) {
            // easy way
            // send all, or only one fragment
            for (int i = 0; i < _numFragments; i++) {
                if (needsSending(i)) {
                    toSend.add(new Fragment(this, i));
                    rv++;
                    if (_fragmentSends != null) {
                        _fragmentSends[i]++;
                        if (_fragmentSends[i] > _maxSends)
                            _maxSends = _fragmentSends[i];
                    }
                }
            }
            if (_fragmentSends == null)
                _maxSends++;
        } else {
            if (_fragmentSends == null) {return rv;}
            // hard way.
            // send the fragments we've sent the least, up to the max size
            int minSendCount = getMinSendCount();
            int sent = 0;
            int overhead = _peer.fragmentOverhead();
            // Send in reverse order,
            // receiver bug workaround.
            // Through 0.9.48, InboundMessageState.PartialBitfield.isComplete() would return true
            // if consecutive fragments were complete, and we would not receive partial acks.
            // Also, if we send the last fragment first, receiver can be more efficient
            // because it knows the size.
            for (int i = _numFragments - 1; i >= 0; i--) {
                if (needsSending(i)) {
                    int count = _fragmentSends[i];
                    if (count == minSendCount) {
                        int sz = fragmentSize(i) + overhead;
                        if (sz <= _allowedSendBytes - sent) {
                            sent += sz;
                            toSend.add(new Fragment(this, i));
                            rv++;
                            _fragmentSends[i]++;
                            if (_fragmentSends[i] > _maxSends)
                                _maxSends = _fragmentSends[i];
                            if (_allowedSendBytes - sent <= overhead)
                                break;
                        }
                    }
                }
            }
        }
        if (rv > 0) {
            if (_pushCount == 0 && _firstSendTime == 0) {
                _firstSendTime = _context.clock().now();
            }
            _pushCount++;
            if (_log.shouldDebug()) {
                String detail = fragmentDetail();
                if (detail.isEmpty()) {
                    _log.debug("Pushed " + rv + " fragments -> " + messageTag());
                } else {
                    _log.debug("Pushed " + rv + " fragments -> " + messageTag() + "\n* " + detail);
                }
            }
        } else {
            if (_log.shouldDebug())
                _log.debug("No fragments pushed -> Window: " + _allowedSendBytes + "B" +
                           " * " + messageTag());
        }
        _allowedSendBytes = 0;
        return rv;
    }

    /**
     * <p>How many fragments in the message.
     * @return the fragment count
     */
    public int getFragmentCount() {
            return _numFragments;
    }

    /**
     * <p>The size of the I2NP message. Does not include any SSU overhead.
     * @return the message size
     */
    public int getMessageSize() { return _messageBuf.length; }

    /**
     * <p>The size in bytes of the fragment.
     * Does NOT include any SSU overhead (SSU2 is 3 for all fragments, + 5 for followon fragments).
     *
     * @param fragmentNum the number of the fragment
     * @return the size of the fragment specified by the number
     */
    public int fragmentSize(int fragmentNum) {
        if (fragmentNum == 0) {
            // SSU2 first frag is 5 bytes bigger
            int fs = _fragmentSize;
            fs += SSU2Util.DATA_FOLLOWON_EXTRA_SIZE;
            return Math.min(_messageBuf.length, fs);
        } else if (fragmentNum + 1 == _numFragments) {
            int last = _messageBuf.length - (fragmentNum * _fragmentSize);
            last -= SSU2Util.DATA_FOLLOWON_EXTRA_SIZE;
            return Math.max(0, last);
        } else {
            return _fragmentSize;
        }
    }

    /**
     * <p>Write a part of the the message onto the specified buffer.
     *
     * @param out target to write
     * @param outOffset into outOffset to begin writing
     * @param fragmentNum fragment to write (0 indexed)
     * @return bytesWritten, NOT including packet overhead
     */
    public int writeFragment(byte[] out, int outOffset, int fragmentNum) {
        int start = _fragmentSize * fragmentNum;
        // SSU2 first frag is 5 bytes bigger
        if (fragmentNum > 0)
            start += SSU2Util.DATA_FOLLOWON_EXTRA_SIZE;
        int toSend = fragmentSize(fragmentNum);
        int end = start + toSend;
        if (end <= _messageBuf.length && outOffset + toSend <= out.length) {
            System.arraycopy(_messageBuf, start, out, outOffset, toSend);
            return toSend;
        } else {
            if (_log.shouldWarn())
                _log.warn("Fragment " + fragmentNum + " does not fit the output buffer -> Writing nothing" +
                          "\n* MsgID: " + getMessageId() + " * Fragment end: " + end + " bytes" +
                          " * Message size: " + _messageBuf.length + " bytes" +
                          "\n* Buffer offset: " + outOffset + " * Buffer size: " + out.length + " bytes");
        }
        return -1;
    }

    /**
     * <p>For CDQ.
     * @since 0.9.3
     */
    @Override
    public void setEnqueueTime(long now) {
        _enqueueTime = now;
    }

    /**
     * <p>For CDQ.
     * @return the enqueue time
     * @since 0.9.3
     */
    @Override
    public long getEnqueueTime() {
        return _enqueueTime;
    }

    /**
     * <p>For CDQ.
     * @since 0.9.3
     */
    @Override
    public void drop() {
        _peer.getTransport().failed(this, false);
    }

    /**
     * <p>For CDPQ.
     * @since 0.9.3
     */
    @Override
    public void setSeqNum(long num) {
        _seqNum = num;
    }

    /**
     * <p>For CDPQ.
     * @return the seq num
     * @since 0.9.3
     */
    public long getSeqNum() {
        return _seqNum;
    }

    /**
     * <p>For CDPQ.
     * @return OutNetMessage priority or 1000 for injected
     * @since 0.9.3
     */
    public int getPriority() {
        return _message != null ? _message.getPriority() : PacketBuilder2.PRIORITY_HIGH;
    }

    /**
     * <p>The message and how far its delivery has got, as labelled segments on one
     * line: the id, the message class, the size, the fragment and volley counts,
     * and the time since it was queued for sending. The type is the class name
     * rather than the type byte, because a reader has no spec open at 3am and the
     * name is what they would grep for.
     *
     * @return the segments, never null and never empty
     * @since 0.9.72+
     */
    String messageTag() {
        StringBuilder buf = new StringBuilder(96);
        buf.append("MsgID: ").append(_i2npMessage.getUniqueId())
           .append(" * Seq: ").append(_seqNum)
           .append(" * Type: ").append(_i2npMessage.getClass().getSimpleName())
           .append(" * Size: ").append(_messageBuf.length).append("B");
        if (_numFragments > 1)
            buf.append(" * Fragments: ").append(_numFragments);
        buf.append(" * Volleys: ").append(_maxSends)
           .append(" * Since queued: ").append(DataHelper.formatDuration(getLifetime()));
        return buf.toString();
    }

    /**
     * <p>The per-fragment detail a stalled message is diagnosed from: the NACKs
     * received, the fragment numbers still unacknowledged, each fragment's size
     * and how many times it has been sent. The three lists are in fragment
     * order, so they line up with each other and with the fragment count in
     * {@link #messageTag()}.
     *
     * @return the segments, or an empty string once the message is complete
     * @since 0.9.72+
     */
    String fragmentDetail() {
        if (isComplete()) {return "";}
        StringBuilder buf = new StringBuilder(64);
        if (_nacks.get() > 0)
            buf.append("NACKs: ").append(_nacks.get()).append(" * ");
        if (_fragmentSends != null) {
            StringBuilder unacked = new StringBuilder(16);
            for (int i = 0; i < _numFragments; i++) {
                if (needsSending(i))
                    unacked.append(' ').append(i);
            }
            if (unacked.length() > 0)
                buf.append("UnACKed:").append(unacked).append(" * ");
            buf.append("Fragment sizes:");
            for (int i = 0; i < _numFragments; i++) {
                buf.append(' ').append(fragmentSize(i));
            }
            buf.append(" * Fragment sends:");
            for (int i = 0; i < _numFragments; i++) {
                buf.append(' ').append(_fragmentSends[i]);
            }
        } else {
            buf.append("UnACKed: all fragments");
        }
        return buf.toString();
    }

    /**
     * <p>A summary of this message state: {@link #messageTag()} on a continuation
     * line, with {@link #fragmentDetail()} beside it while the message is still
     * outstanding.
     */
    @Override
    public String toString() {
        String detail = fragmentDetail();
        return "\n* " + messageTag() + (detail.isEmpty() ? "" : " * " + detail);
    }
}

package net.i2p.router.transport.udp;
import net.i2p.data.ByteArray;
import net.i2p.data.DataFormatException;
import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.router.util.CDQEntry;
import net.i2p.util.ByteCache;
import net.i2p.util.Log;

import java.util.Arrays;

/**
 * <p>Hold the raw data fragments of an inbound message.
 */
class InboundMessageState implements CDQEntry {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for the inbound message. */
    private final Log _log;
    /** <p>The message id being reassembled. */
    private final long _messageId;
    /** <p>The peer the message came from. */
    private final Hash _from;
    /** <p>Fragments received, by fragment number. */
    private ByteArray[] _fragments;
    /** <p>Highest fragment number seen. */
    private int _lastFragment;
    /** <p>When the first fragment arrived. */
    private final long _receiveBegin;
    /** <p>When the complete message is enqueued. */
    private long _enqueueTime;
    /** <p>Total size of the reassembled message. */
    private int _completeSize;
    /** <p>True once the message was released to the job queue. */
    private volatile boolean _released;
    /** <p>Fragments received so far. */
    private int _receivedCount;
    /** <p>Lock for the reassembly state. */
    private final Object lock = new Object();

    /** <p>Time allowed to reassemble a message. */
    private static final long MAX_RECEIVE_TIME = 10*1000L;
    /**
     * <p>Maximum number of fragments per message.
     */
    public static final int MAX_FRAGMENTS = 32;
    /** <p>Largest fragment size, in bytes. */
    private static final int MAX_FRAGMENT_SIZE = UDPPacket.MAX_PACKET_SIZE;
    /** <p>Pooled buffers for the fragments. */
    private static final ByteCache _fragmentCache = ByteCache.getInstance(64, MAX_FRAGMENT_SIZE);

    /**
     * <p>Creates a new InboundMessageState with no fragments.
     * @param ctx the router context
     * @param messageId the ID of the message the fragments belong to
     * @param from the peer the fragments arrive from
     */
    public InboundMessageState(RouterContext ctx, long messageId, Hash from) {
        _context = ctx;
        _log = ctx.logManager().getLog(InboundMessageState.class);
        _messageId = messageId;
        _from = from;
        _fragments = new ByteArray[8]; // Start small, grow as needed
        _lastFragment = -1;
        _completeSize = -1;
        _receivedCount = 0;
        _receiveBegin = ctx.clock().now();
    }

    /**
     * <p>Creates an InboundMessageState and stores the first received fragment.
     * @param ctx the router context
     * @param messageId the ID of the message the fragments belong to
     * @param from the peer the fragments arrive from
     * @param data buffer holding the fragment payload
     * @param off index in data at which this fragment starts
     * @param len number of fragment bytes to copy out of data
     * @param fragmentNum zero-based position of this fragment in the message
     * @param isLast true if this fragment completes the message, so its total
     *               size is now known
     * @throws DataFormatException if fragment is invalid
     */
    public InboundMessageState(RouterContext ctx, long messageId, Hash from,
                               byte[] data, int off, int len, int fragmentNum, boolean isLast)
                               throws DataFormatException {
        _context = ctx;
        _log = ctx.logManager().getLog(InboundMessageState.class);
        _messageId = messageId;
        _from = from;
        if (isLast) {
            if (fragmentNum > MAX_FRAGMENTS)
                throw new DataFormatException("corrupt - too many fragments: " + fragmentNum);
            int neededSize = fragmentNum + 1;
            _fragments = new ByteArray[Math.min(neededSize, MAX_FRAGMENTS)];
        } else {
            _fragments = new ByteArray[8]; // Start small, grow as needed
        }
        _lastFragment = -1;
        _completeSize = -1;
        _receivedCount = 0;
        _receiveBegin = ctx.clock().now();
        if (!receiveFragment(data, off, len, fragmentNum, isLast))
            throw new DataFormatException("corrupt");
    }

    /**
     * <p>Receives and stores a fragment.
     * @param data the buffer holding the fragment payload
     * @param off index in data at which this fragment starts
     * @param len number of fragment bytes to copy out of data
     * @param fragmentNum zero-based position of this fragment in the message
     * @param isLast true if this fragment completes the message
     * @return true if successful, false if corrupt or invalid
     */
    public boolean receiveFragment(byte[] data, int off, int len, int fragmentNum, boolean isLast) {
        synchronized(lock) {
            // Grow array if needed, but cap at MAX_FRAGMENTS
            if (fragmentNum >= _fragments.length) {
                if (fragmentNum >= MAX_FRAGMENTS) {
                    // Throttled: the fragment number is attacker-supplied. MAX_FRAGMENTS
                    // is a constant, so it adds nothing to a per-fragment line.
                    _log.warnThrottled("ssu-inbound-frag-num",
                                       "Invalid fragment number " + fragmentNum + " -> Dropping it" +
                                       "\n* Peer: [" + _from.toShortBase64() + "] * MsgID: " + _messageId);
                    return false;
                }
                // Grow the array to accommodate the fragment
                int newSize = Math.min(fragmentNum + 1, MAX_FRAGMENTS);
                _fragments = Arrays.copyOf(_fragments, newSize);
            }
            if (_fragments[fragmentNum] == null) {
                ByteArray message = _fragmentCache.acquire();
                System.arraycopy(data, off, message.getData(), 0, len);
                message.setValid(len);
                _fragments[fragmentNum] = message;
                _receivedCount++;
                if (isLast) {
                    if (_lastFragment >= 0) {
                        _log.warnThrottled("ssu-inbound-frag-multi-last",
                                           "Multiple last fragments -> Dropping the message" +
                                           "\n* Peer: [" + _from.toShortBase64() + "] * MsgID: " + _messageId +
                                           " * Fragment: " + fragmentNum);
                        return false;
                    }
                    _lastFragment = fragmentNum;
                } else if (_lastFragment >= 0 && fragmentNum >= _lastFragment) {
                    _log.warnThrottled("ssu-inbound-frag-after-last",
                                       "Fragment after the last one -> Dropping the message" +
                                       "\n* Peer: [" + _from.toShortBase64() + "] * MsgID: " + _messageId +
                                       " * Fragment: " + fragmentNum + " * Last: " + _lastFragment);
                    return false;
                }
                if (_log.shouldDebug())
                    _log.debug("New fragment " + fragmentNum + " for message " + _messageId +
                               " -> Size: " + len + " bytes * Last: " + isLast);
            } else {
                if (_log.shouldDebug())
                    _log.debug("Received fragment " + fragmentNum + " for message " + _messageId
                               + " again, old size=" + _fragments[fragmentNum].getValid()
                               + " and new size=" + len);
            }
            return true;
        }
    }

    /**
     * <p>Returns whether the specified fragment has been received.
     * @param fragmentNum zero-based position of the fragment in the message
     * @return whether fragment is present
     */
    public boolean hasFragment(int fragmentNum) {
        synchronized(lock) {
            if (fragmentNum >= _fragments.length)
                return false;
            return _fragments[fragmentNum] != null;
        }
    }

    /**
     * <p>Returns true if all fragments up to last have been received.
     * @return true if every fragment up to the last one has arrived
     */
    public boolean isComplete() {
        synchronized(lock) {
            int last = _lastFragment;
            if (last < 0) return false;
            return _receivedCount == (last + 1);
        }
    }

    /**
     * <p>Returns true if message has expired (received more than 10s ago).
     * @return true if more than MAX_RECEIVE_TIME has elapsed since the first fragment
     */
    public boolean isExpired() {
        return _context.clock().now() > _receiveBegin + MAX_RECEIVE_TIME;
    }

    /**
     * <p>Returns the message lifetime in milliseconds.
     * @return milliseconds elapsed since the first fragment arrived
     */
    public long getLifetime() {
        return _context.clock().now() - _receiveBegin;
    }

    /**
     * <p>The enqueue time for queueing.
     */
    public void setEnqueueTime(long now) {
        synchronized(lock) {
            _enqueueTime = now;
        }
    }

    /**
     * <p>The enqueue time.
     * @return ms since epoch when the message was enqueued
     */
    public long getEnqueueTime() {
        synchronized(lock) {
            return _enqueueTime;
        }
    }

    /**
     * <p>Drops and releases resources.
     */
    public void drop() {
        releaseResources();
    }

    /**
     * <p>The Hash of the sender.
     * @return hash of the sending peer, as taken from the session
     */
    public Hash getFrom() { return _from; }

    /**
     * <p>The message ID.
     * @return the 64-bit SSU2 message id
     */
    public long getMessageId() { return _messageId; }

    /**
     * <p>The total size of the complete message in bytes.
     * @return the complete size
     * @throws IllegalStateException if message incomplete or released
     */
    public int getCompleteSize() {
        synchronized(lock) {
            if (_completeSize < 0) {
                if (_lastFragment < 0)
                    throw new IllegalStateException("Last fragment not set");
                if (_released)
                    throw new IllegalStateException("SSU IMS 2 Use after free");
                int size = 0;
                for (int i = 0; i <= _lastFragment; i++) {
                    ByteArray frag = _fragments[i];
                    if (frag == null)
                        throw new IllegalStateException("null fragment " + i + '/' + _lastFragment);
                    size += frag.getValid();
                }
                _completeSize = size;
            }
            return _completeSize;
        }
    }

    /**
     * <p>Creates a bitfield representing received fragments.
     * @return a bitfield marking every fragment received so far
     */
    public ACKBitfield createACKBitfield() {
        synchronized(lock) {
            int last = _lastFragment;
            int sz = (last >= 0) ? last + 1 : _fragments.length;
            return new PartialBitfield(_messageId, _fragments, sz);
        }
    }

    /** <p>Bitfield of the fragments received so far. */
    private static final class PartialBitfield implements ACKBitfield {
        /** <p>The message id the bitfield refers to. */
        private final long _bitfieldMessageId;
        /** <p>Total fragments of the message. */
        private final int _fragmentCount;
        /** <p>Fragments acknowledged in the bitfield. */
        private final int _ackCount;
        /** <p>Highest fragment number in the bitfield. */
        private final int _highestReceived;
        /** <p>The fragment ack bits. */
        private final long _fragmentAcks;

        /**
         * <p>Builds the bitfield from the fragments received.
         *
         * @param messageId the message id
         * @param data the fragment array
         * @param size the total fragment count
         */
        public PartialBitfield(long messageId, Object[] data, int size) {
            if (size > MAX_FRAGMENTS)
                throw new IllegalArgumentException();
            _bitfieldMessageId = messageId;
            int ackCount = 0;
            int highestReceived = -1;
            long acks = 0;
            for (int i = 0; i < size; i++) {
                if (data[i] != null) {
                    acks |= mask(i);
                    ackCount++;
                    highestReceived = i;
                }
            }
            _fragmentAcks = acks;
            _fragmentCount = size;
            _ackCount = ackCount;
            _highestReceived = highestReceived;
        }

        /**
         * <p>Returns the ack bit for a fragment number.
         *
         * @param fragment the fragment number
         * @return the bit mask
         */
        private static long mask(int fragment) {
            return 1L << fragment;
        }

        public int fragmentCount() { return _fragmentCount; }
        public int ackCount() { return _ackCount; }
        public int highestReceived() { return _highestReceived; }
        public long getMessageId() { return _bitfieldMessageId; }

        public boolean received(int fragmentNum) {
            if (fragmentNum < 0 || fragmentNum > _highestReceived)
                return false;
            return (_fragmentAcks & mask(fragmentNum)) != 0;
        }

        public boolean receivedComplete() { return _ackCount == _fragmentCount; }

        @Override
        public String toString() {
            StringBuilder buf = new StringBuilder(64);
            buf.append("Outbound Partial ACK of [");
            buf.append(_bitfieldMessageId);
            buf.append("] Highest: ").append(_highestReceived);
            buf.append(" with ").append(_ackCount).append(" ACKs for fragments [");
            for (int i = 0; i <= _highestReceived; i++) {
                if (received(i))
                    buf.append(i).append(' ');
            }
            buf.append(" / ").append(_highestReceived + 1).append("]");
            return buf.toString();
        }
    }

    /**
     * <p>Releases all cached fragments and marks this state as released.
     */
    public void releaseResources() {
        synchronized(lock) {
            _released = true;
            for (int i = 0; i < _fragments.length; i++) {
                if (_fragments[i] != null) {
                    _fragmentCache.release(_fragments[i]);
                    _fragments[i] = null;
                }
            }
        }
    }

    /**
     * <p>Whether the pooled fragment buffers have been returned already.
     *
     * @return true once releaseResources() has run on this state
     * @since 0.9.72+
     */
    public boolean isReleased() {
        return _released;
    }

    /**
     * <p>The array of fragments, throws if already released.
     * @return the fragment array, indexed by fragment number
     */
    public ByteArray[] getFragments() {
        synchronized(lock) {
            if (_released) {
                RuntimeException e = new IllegalStateException("Use after free: " + _messageId);
                _log.error("SSU IMS", e);
                throw e;
            }
            return _fragments;
        }
    }

    /**
     * <p>Number of fragments received or expected.
     * @return the fragment count
     */
    public int getFragmentCount() {
        synchronized(lock) {
            return _lastFragment + 1;
        }
    }

    /**
     * <p>A string summary of this message state.
     */
    @Override
    public String toString() {
        synchronized(lock) {
            StringBuilder buf = new StringBuilder(256);
            buf.append("\n* Inbound Message: ").append(_messageId);
            buf.append(" from [").append(_from.toString().substring(0,6)).append("]");
            if (isComplete()) {
                buf.append(" completely received with ");
                buf.append(_completeSize).append(" bytes in ");
                buf.append(_lastFragment + 1).append(" fragments");
            } else {
                for (int i = 0; i <= _lastFragment; i++) {
                    buf.append(" fragment ").append(i);
                    ByteArray ba = _fragments[i];
                    if (ba != null)
                        buf.append(": known at size ").append(ba.getValid());
                    else
                        buf.append(": unknown");
                }
            }
            buf.append(" (Lifetime: ").append(getLifetime()).append("ms)");
            return buf.toString();
        }
    }
}

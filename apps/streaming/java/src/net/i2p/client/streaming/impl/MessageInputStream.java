/* I2PTunnel is GPL'ed (with the exception mentioned in I2PTunnel.java)
 * (c) 2003 - 2004 mihi
 */
package net.i2p.client.streaming.impl;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import net.i2p.I2PAppContext;
import net.i2p.data.ByteArray;
import net.i2p.util.Log;

/**
 * <p>InputStream implementation that accepts messages arriving out of order
 * and presents the data in proper sequence for reading.
 * <p>This class buffers incoming data blocks and reorders them transparently,
 * ensuring a continuous byte stream to the caller. It supports:
 * <ul>
 *   <li>Out-of-order message handling</li>
 *   <li>Flow control via blocking reads</li>
 *   <li>Optional read timeouts</li>
 *   <li>EOF signaling via {@link #closeReceived()}</li>
 *   <li>Error propagation via streamErrorOccurred()</li>
 * </ul>
 * <p><b>Thread Safety:</b> This class is synchronized internally and safe for use by one reader thread
 * and potentially multiple message-receiving threads.
 * <p><b>Performance:</b> Designed for high-throughput scenarios such as large file downloads.
 * Avoids unnecessary copying by using {@link ByteArray} references.
 * <p><b>Lifecycle:</b> The stream can be closed locally or receive an EOF signal remotely.
 * Once closed, no further reads or message receptions are allowed.
 * <p><b>Usage:</b> This class sits at the end of the streaming receive chain —
 * the session's messages become packets, packets are matched to a connection,
 * and the bytes of those messages arrive here in order for the reader.
 * <figure class="diagram">
 * <svg class="dgm" viewBox="0 0 940 130" role="img" aria-labelledby="mis-chain-title mis-chain-desc" xmlns="http://www.w3.org/2000/svg" style="min-width:940px">
 * <title id="mis-chain-title">Where MessageInputStream sits in the receive chain</title>
 * <desc id="mis-chain-desc">An I2PSession hands its messages to the MessageHandler, which hands them to the PacketHandler, which hands them to the ConnectionPacketHandler, which hands them to the MessageInputStream. This class is the last of the five.</desc>
 * <text class="dgm-heading" x="24" y="26">THE RECEIVE CHAIN, LEFT TO RIGHT</text>
 * <g class="dgm-arrow">
 * <line x1="115" y1="72" x2="182" y2="72" marker-end="url(#mis-chain-head)"/>
 * <line x1="303" y1="72" x2="370" y2="72" marker-end="url(#mis-chain-head)"/>
 * <line x1="484" y1="72" x2="551" y2="72" marker-end="url(#mis-chain-head)"/>
 * <line x1="740" y1="72" x2="807" y2="72" marker-end="url(#mis-chain-head)"/>
 * </g>
 * <defs>
 * <marker id="mis-chain-head" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse"><path class="dgm-head" d="M 0 0 L 10 5 L 0 10 z"/></marker>
 * </defs>
 * <rect class="dgm-node" x="24" y="44" width="91" height="56" rx="6"/>
 * <text class="dgm-name" x="70" y="76" text-anchor="middle">I2PSession</text>
 * <rect class="dgm-node" x="182" y="44" width="121" height="56" rx="6"/>
 * <text class="dgm-name" x="243" y="76" text-anchor="middle">MessageHandler</text>
 * <rect class="dgm-node" x="370" y="44" width="114" height="56" rx="6"/>
 * <text class="dgm-name" x="427" y="76" text-anchor="middle">PacketHandler</text>
 * <rect class="dgm-node" x="551" y="44" width="189" height="56" rx="6"/>
 * <text class="dgm-name" x="646" y="76" text-anchor="middle">ConnectionPacketHandler</text>
 * <rect class="dgm-focal" x="807" y="44" width="106" height="56" rx="6"/>
 * <text class="dgm-name" x="860" y="68" text-anchor="middle">MessageInput</text>
 * <text class="dgm-name" x="860" y="86" text-anchor="middle">Stream</text>
 * </svg>
 * </figure>
 */
class MessageInputStream extends InputStream {

    /**
     * <p>Initial capacity for internal lists and maps.
     * Helps avoid frequent reallocations for common use cases.
     */
    private static final int INITIAL_CAPACITY = 4;

    /**
     * <p>Minimum number of ready buffers before limiting applies.
     * Helps prevent unnecessary buffering limits on slow systems.
     */
    private static final int MIN_READY_BUFFERS = 128;

    /**
     * <p>Maximum number of packets to buffer regardless of byte size.
     * Prevents excessive memory usage with small packets while allowing
     * higher packet counts for better throughput.
     */
    private static final int MAX_PACKET_COUNT = 2048;

    /** <p>Logger for the message input stream. */
    private final Log _log;
    /**
     * <p>Fully received data blocks ready for reading, oldest first. A deque, because
     * the read path consumes from the head on every block, which an ArrayList did
     * by shifting every remaining element.
     */
    private final Deque<ByteArray> _readyDataBlocks;
    /** <p>Current read position within the active ready block. */
    private int _readyDataBlockIndex;
    /** <p>ID of the highest block fully received in order. */
    private long _highestReadyBlockId;
    /** <p>ID of the highest block received (including out-of-order). */
    private long _highestBlockId;
    /** <p>Blocks received out of order, keyed by block ID. */
    private final Map<Long, ByteArray> _notYetReadyBlocks;

    /** <p>Whether an EOF signal has been received from the remote peer. */
    private boolean _closeReceived;
    /** <p>Whether this stream has been closed locally for reading. */
    private final AtomicBoolean _locallyClosed = new AtomicBoolean(false);
    /** <p>Read timeout in milliseconds before returning -1. */
    private volatile int _readTimeout = I2PSocketOptionsImpl.DEFAULT_READ_TIMEOUT;
    /** <p>Error that caused the stream to fail, or null if healthy. */
    private IOException _streamError;
    /** <p>Total number of bytes read from this stream. */
    private long _readTotal;

    /** <p>Largest size of one message block. */
    private final int _maxMessageSize; // Max size per message block
    /** <p>Most messages in the receive window. */
    private final int _maxWindowSize;  // Max number of messages in window

    /**
     * <p>Maximum size the receive buffer can grow to via dynamic growth.
     * Matches ConnectionOptions default cap.
     */
    private static final int MAX_GROW_BUFFER = 8 * 1024 * 1024;

    /** <p>Largest total buffer size in bytes. */
    private int _maxBufferSize;  // Max total buffer size in bytes

    /**
     * <p>The size this stream was configured with. Dynamic growth goes above it,
     * the decay never goes below it - the configured size is derived from the
     * window and the message size, so a smaller buffer would drop data the
     * window is able to deliver.
     */
    private final int _configuredBufferSize;

    /**
     * <p>Most bytes buffered since the last decay check. The peak, not the current
     * level, is what shows whether a grown buffer is actually in use.
     */
    private int _peakBuffered;

    /** <p>Most packets held regardless of size. */
    private final int _maxPacketCount; // Max number of packets regardless of size

    /** <p>Buffer for single byte reads. */
    private final byte[] _oneByte = new byte[1]; // For single-byte reads
    /** <p>Lock for the synchronized buffer access. */
    private final Object _dataLock = new Object(); // Lock for synchronized access

    /**
     * <p>Sentinel used for out-of-order duplicates when stream is closed.
     * When locallyClosed is true and an out-of-order message arrives, we store this sentinel
     * instead of the actual payload to prevent memory accumulation while still allowing
     * {@link #canAccept(long, int)} to return true for retransmits of already-processed messages.
     * This enables proper handling of late-arriving duplicate packets after stream closure.
     * <p>It is also what {@link #messageReceived(long, ByteArray)} normalises a null
     * payload to, so no value in {@link #_notYetReadyBlocks} is ever null: the
     * promotion loop reads a null value as a missing entry and stops promoting,
     * and the two teardown paths dereference the values.
     * <p>Note: the payload size of this sentinel is 0, so it does not count toward
     * {@link #_readyDataSize} or buffer limits.  See {@link #canAccept(long, int)}.
     */
    private static final ByteArray DUMMY_BA = new ByteArray(null);

    /**
     * <p>Total bytes of the ready data blocks, for a fast available and
     * canAccept.
     */
    private int _readyDataSize = 0;

    /**
     * <p>Total bytes held in {@link #_notYetReadyBlocks}, the counterpart of
     * {@link #_readyDataSize} for the blocks waiting on a gap. Both halves have
     * to be counted against {@link #_maxBufferSize}: an estimate based on the
     * configured message size says nothing about the bytes actually held,
     * because a data packet may carry up to {@link Packet#MAX_PAYLOAD_SIZE} no
     * matter what size the connection negotiated.
     * <p>
     * The {@link #DUMMY_BA} sentinel counts 0 bytes, which is what keeps a
     * retransmit on a closed stream from adding anything.
     */
    private int _notYetReadySize = 0;

    /**
     * <p>New stream with the specified buffer limits.
     *
     * @param ctx Application context for logging and utilities
     * @param maxMessageSize Max size of a single message block
     * @param maxWindowSize Max number of messages in the window
     * @param maxBufferSize Max total size of all buffered data
     */
    public MessageInputStream(I2PAppContext ctx, int maxMessageSize, int maxWindowSize, int maxBufferSize) {
        this(ctx, maxMessageSize, maxWindowSize, maxBufferSize, MAX_PACKET_COUNT);
    }

    /**
     * <p>New stream with the specified buffer limits.
     *
     * @param ctx Application context for logging and utilities
     * @param maxMessageSize Max size of a single message block
     * @param maxWindowSize Max number of messages in the window
     * @param maxBufferSize Max total size of all buffered data
     * @param maxPacketCount Max number of packets regardless of byte size
     */
    public MessageInputStream(I2PAppContext ctx, int maxMessageSize, int maxWindowSize, int maxBufferSize, int maxPacketCount) {
        _log = ctx.logManager().getLog(MessageInputStream.class);
        _readyDataBlocks = new ArrayDeque<>(INITIAL_CAPACITY);
        _notYetReadyBlocks = new HashMap<>(INITIAL_CAPACITY);
        _highestReadyBlockId = -1;
        _highestBlockId = -1;
        _maxMessageSize = maxMessageSize;
        _maxWindowSize = maxWindowSize;
        _configuredBufferSize = maxBufferSize;
        _maxBufferSize = maxBufferSize;
        _maxPacketCount = maxPacketCount;
    }

    /**
     * <p>Returns the highest consecutive block ID that has been fully received and marked ready.
     *
     * @return highest ready block ID, or -1 if none
     */
    public long getHighestReadyBlockId() {
        synchronized (_dataLock) {
            return _highestReadyBlockId;
        }
    }

    /**
     * <p>Returns the highest block ID received so far, regardless of order.
     *
     * @return highest block ID received, or -1 if none
     */
    public long getHighestBlockId() {
        synchronized (_dataLock) {
            return _highestBlockId;
        }
    }

    /**
     * <p>Total number of bytes queued up in ready buffers.
     * Does not throw IOException on closed stream.
     *
     * @return number of bytes waiting to be read
     */
    public int getTotalReadySize() {
        synchronized (_dataLock) {
            if (_locallyClosed.get()) {
                return 0;
            }
            return _readyDataSize - _readyDataBlockIndex;
        }
    }

    /**
     * <p>Checks if this stream has been closed locally.
     *
     * @return true if closed, false otherwise
     */
    public boolean isLocallyClosed() {
        return _locallyClosed.get();
    }

    /**
     * <p>Determines whether the stream can accept a new message.
     * <p>
     * A packet at or below the highest block already delivered is a duplicate and
     * is accepted, and so is a zero-length packet - a CLOSE, an ACK-only
     * keepalive - which is not buffered and so needs no room of its own. Neither
     * is accepted from further ahead than the receive buffer could hold blocks: a
     * packet that far ahead is not one we are waiting for, and an empty one still
     * moves the high-water mark that every ACK we send reports.
     * <p>
     * A zero-length packet is accepted even once the input is closed locally, as
     * the protocol requires: the peer's CLOSE carries the last sequence number and
     * no payload, and refusing it would answer a clean shutdown with a RESET. Only
     * a packet that carries data is refused there, and then only unless it is a
     * retransmit of a block still held for a gap.
     *
     * @param messageId The sequence ID of the message
     * @param payloadSize Size of the message payload
     * @return true if the message can be accepted, false otherwise
     */
    public boolean canAccept(long messageId, int payloadSize) {
        synchronized (_dataLock) {
            if (messageId <= _highestReadyBlockId) {
                return true;
            }

            // A block ID further ahead than the buffer could ever hold blocks is
            // not a block we are waiting for, whatever the byte accounting below
            // concludes, and a zero-length packet is no exception: it is accepted
            // below without being counted, and messageReceived() still moves the
            // high-water mark through it, so every ACK we then send claims we
            // have received the gap it jumped over.
            // Anchored at the highest block delivered, not the highest received: a
            // far-ahead block, empty or not, raises the received mark without
            // filling the gap under it, so anchoring there lets the peer ratchet
            // the sequence forward a bound's length at a time and every ACK we
            // send reports a bigger gap than the last.
            // Checked first because it is one comparison, and before the closed
            // test below so a closed input refuses a jumped sequence number the
            // same way an open one does.
            if (messageId > _highestReadyBlockId + maxBlocksAhead()) {
                logSequenceGap(messageId);
                return false;
            }

            // A zero-length packet holds nothing, so it needs no room in the
            // buffer - but it has to be a block we are waiting for first.
            if (payloadSize <= 0) {
                return true;
            }

            // Closed for reading: a retransmit of a block we are still holding is
            // worth taking, anything new is refused and answered with a RESET.
            if (_locallyClosed.get()) {
                return _notYetReadyBlocks.containsKey(messageId);
            }

            // Both halves of the buffer hold memory, so both are counted. The
            // blocks waiting on a gap are the ones an attacker can fill.
            int buffered = (_readyDataSize - _readyDataBlockIndex) + _notYetReadySize;

            if (messageId < MIN_READY_BUFFERS && buffered < _maxBufferSize / 2) {
                return true;
            }

            // Check both byte-based and packet-based limits. The packet count is
            // an estimate - it prices every block at the negotiated message size
            // - so the bytes actually held are checked beside it. A peer that
            // withholds one early block and sends the rest at the wire's
            // MAX_PAYLOAD_SIZE fills the count estimate at a nineteenth of the
            // memory it really costs, so the buffer cap stops binding long
            // before the memory it names is reached.
            int totalPackets = _readyDataBlocks.size() + _notYetReadyBlocks.size();
            if (totalPackets * _maxMessageSize < _maxBufferSize &&
                totalPackets < _maxPacketCount &&
                buffered + payloadSize < _maxBufferSize) {
                return true;
            }

            if (_notYetReadyBlocks.containsKey(messageId)) {
                return true;
            }

            int available = _maxBufferSize - buffered;
            if (available < payloadSize) {
                logBufferFull(messageId, available);
                return false;
            }

            int allowedBlocks = available / _maxMessageSize;
            if (messageId > _highestReadyBlockId + allowedBlocks) {
                logBufferBlockWindowExceeded(messageId);
                return false;
            }

            if (_readyDataBlocks.size() >= 8 * _maxWindowSize) {
                logTooManyReadyBlocks(messageId);
                return false;
            }

            return true;
        }
    }

    /**
     * <p>Try to grow the receive buffer when canAccept() returns false.
     * Doubles the buffer size up to a reasonable cap (8MB) to reduce
     * choke frequency for high-throughput connections.
     *
     * @return true if the buffer was grown, false if already at cap
     */
    public boolean growBuffer() {
        synchronized (_dataLock) {
            int newSize = _maxBufferSize * 2;
            if (newSize > MAX_GROW_BUFFER) {
                if (_maxBufferSize < MAX_GROW_BUFFER) {
                    _maxBufferSize = MAX_GROW_BUFFER;
                    return true;
                }
                return false;
            }
            _maxBufferSize = newSize;
            return true;
        }
    }

    /**
     * <p>Decide the receive-buffer cap once the reader has emptied the buffer.
     * <p>
     * The peak, not the current level, is the signal: it says how much buffer
     * the drain just finished actually needed. Keeping room for twice the peak
     * means a connection that is genuinely using the larger buffer keeps it, and
     * the cap converges on the working set instead of alternating a grow with a
     * shrink on every burst.
     *
     * @param current the cap in effect, in bytes
     * @param floor the configured size, which the cap never falls below
     * @param peak most bytes buffered since the previous check, in bytes
     * @return the new cap: half of current clamped to floor, or current if the
     *         peak shows the larger buffer is in use
     * @since 0.9.72+
     */
    static int decayBufferSize(int current, int floor, int peak) {
        if (current <= floor) {
            return current;
        }
        if (peak * 2 >= current) {
            return current;
        }
        return Math.max(floor, current / 2);
    }

    /**
     * <p>Decay the receive-buffer cap toward the configured size after the reader
     * empties the buffer.
     * <p>
     * Without this the cap only ratchets up. One transient burst that trips
     * canAccept() doubles it, and every later packet on that connection is then
     * judged against the larger window for the rest of its life, so the memory
     * stays committed whether the traffic needs it or not.
     * <p>
     * Caller must hold _dataLock.
     *
     * @since 0.9.72+
     */
    private void decayBuffer() {
        _maxBufferSize = decayBufferSize(_maxBufferSize, _configuredBufferSize, _peakBuffered);
        _peakBuffered = 0;
    }

    /**
     * <p>Record the buffered level for the decay check.
     * <p>
     * Caller must hold _dataLock.
     *
     * @since 0.9.72+
     */
    private void noteBuffered() {
        int buffered = (_readyDataSize - _readyDataBlockIndex) + _notYetReadySize;
        if (buffered > _peakBuffered) {
            _peakBuffered = buffered;
        }
    }

    /**
     * <p>Current receive-buffer cap, including any growth done by growBuffer().
     *
     * @return the cap in bytes
     * @since 0.9.72+
     */
    int getMaxBufferSize() {
        synchronized (_dataLock) {
            return _maxBufferSize;
        }
    }

    /**
     * <p>Combined canAccept with automatic buffer growth.
     * If the buffer is full, tries to grow it before rejecting.
     *
     * @param messageId the inbound message being offered
     * @param payloadSize the size in bytes the message needs
     * @return true if the message can be accepted (possibly after buffer growth)
     */
    public boolean ensureCanAccept(long messageId, int payloadSize) {
        if (canAccept(messageId, payloadSize)) {
            return true;
        }
        if (growBuffer()) {
            return canAccept(messageId, payloadSize);
        }
        return false;
    }

    /**
     * <p>Logs a message that did not fit the buffer.
     *
     * @param messageId the message that did not fit
     * @param available bytes still available in the buffer
     */
    private void logBufferFull(long messageId, int available) {
        _log.warnThrottled("streaming-buffer-size-exceeded",
                           Log.packRow("Dropping message " + messageId +
                                         " -> Buffer size exceeded",
                                         Collections.singletonList("Available: " + available +
                                                                   " bytes")));
        synchronized (_dataLock) {
            _dataLock.notifyAll();
        }
    }

    /**
     * <p>Logs a block beyond the receive window.
     *
     * @param messageId the message that was too far ahead
     */
    private void logBufferBlockWindowExceeded(long messageId) {
        _log.warnThrottled("streaming-message-block-window",
                           "Dropping message " + messageId + " -> Beyond the buffer block window");
        synchronized (_dataLock) {
            _dataLock.notifyAll();
        }
    }

    /**
     * <p>Most block IDs ahead of the highest block delivered that the receive buffer
     * could hold at all. {@link #canAccept(long, int)} and the NACK scan use this
     * one bound so they cannot disagree about what counts as a gap, and both
     * measure it from the delivered block, not the highest one received, so a peer
     * that jumps the sequence number cannot move the bound it is being refused
     * against.
     *
     * @return the block count, at least 1
     * @since 0.9.72+
     */
    private int maxBlocksAhead() {
        return _maxBufferSize / _maxMessageSize + 1;
    }

    /**
     * <p>Logs a packet whose sequence number is further ahead than the receive buffer
     * could hold blocks, which is what a peer that jumps the sequence number sends.
     * Called with {@link #_dataLock} held.
     *
     * @param messageId the message that was refused
     */
    private void logSequenceGap(long messageId) {
        _log.warnThrottled("streaming-seq-gap-refused",
                           "Message sequence number jumped -> Refusing it * Message: " + messageId +
                           " * Highest delivered: " + _highestReadyBlockId);
    }

    /**
     * <p>Logs a block held back by too many ready blocks.
     *
     * @param messageId the message that was held back
     */
    private void logTooManyReadyBlocks(long messageId) {
        _log.warnThrottled("streaming-too-many-ready-blocks",
                           "Dropping message " + messageId + " -> Too many ready blocks");
        synchronized (_dataLock) {
            _dataLock.notifyAll();
        }
    }

    /**
     * <p>Missing block IDs between the highest ready block and highest received block.
     * Two-pass to avoid ArrayList allocation inside the lock.
     *
     * @return array of missing block IDs, empty if none
     */
    public long[] getNacks() {
        synchronized (_dataLock) {
            return getNacksLocked();
        }
    }

    /**
     * <p>Returns missing block IDs. Must be called while holding {@link #_dataLock}.
     * <p>
     * The scan is bounded twice: it stops once the wire's NACK count is full, and
     * it never looks further ahead than the receive buffer could hold blocks.
     * {@link #canAccept(long, int)} admits a block at most that many IDs past the
     * highest one ready, so a gap beyond that cannot be a block we are waiting
     * for, and a peer that jumps the sequence number cannot turn every ACK into a
     * full-window scan under the data lock.
     *
     * @return array of missing block IDs, empty if none
     * @since 0.9.71+
     */
    long[] getNacksLocked() {
        long start = _highestReadyBlockId + 1;
        // Most blocks the buffer can hold at all, so the most gaps that can exist.
        long end = Math.min(_highestBlockId, start + maxBlocksAhead());
        if (start >= end)
            return new long[0];
        // First pass: count missing blocks, stopping at the wire's limit.
        int count = 0;
        for (long i = start; i < end && count < Packet.MAX_NACKS; i++) {
            if (!_notYetReadyBlocks.containsKey(i))
                count++;
        }
        if (count == 0)
            return new long[0];
        // The wire's NACK count is one byte (Packet.MAX_NACKS); keep the
        // lowest gaps — they are the head-of-line ones the sender's recovery
        // acts on first — and drop the rest rather than corrupting the
        // packet with a wrapped count.
        long[] array = new long[count];
        int idx = 0;
        for (long i = start; i < end && idx < count; i++) {
            if (!_notYetReadyBlocks.containsKey(i))
                array[idx++] = i;
        }
        return array;
    }

    /**
     * <p>Updates the ACK and NACK fields of a packet based on current stream state.
     *
     * @param packet Packet to update
     */
    public void updateAcks(PacketLocal packet) {
        if (packet.getSendStreamId() > 0 || !packet.isFlagSet(Packet.FLAG_SYNCHRONIZE)) {
            synchronized (_dataLock) {
                packet.setAckThrough(_highestBlockId);
                long[] nacks = getNacksLocked();
                if (nacks.length > 0)
                    packet.setNacks(nacks);
            }
        } else {
            packet.setAckThrough(-1); // Don't send ACK 0 for retransmitted SYN packets
        }
    }

    /**
     * <p>Notifies the stream that no more messages will be received after the current highest.
     * Buffered data remains accessible until read.
     */
    public void closeReceived() {
        synchronized (_dataLock) {
            // Promote any contiguous blocks from _notYetReadyBlocks before marking EOF,
            // so data received out of order (but before FIN) is not discarded.
            long cur = _highestReadyBlockId + 1;
            while (_notYetReadyBlocks.containsKey(cur)) {
                ByteArray ba = _notYetReadyBlocks.remove(cur);
                _notYetReadySize -= ba.getValid();
                if (ba.getData() != null && ba.getValid() > 0) {
                    _readyDataBlocks.addLast(ba);
                    _readyDataSize += ba.getValid();
                }
                _highestReadyBlockId = cur;
                cur++;
            }
            noteBuffered();
            if (_log.shouldDebug()) {
                _log.debug("Close received -> Draining the buffered blocks"
                        + "\n* Ready blocks: " + _readyDataBlocks.size()
                        + " * Pending blocks: " + _notYetReadyBlocks.size()
                        + "\n* Highest ready block: " + _highestReadyBlockId
                        + " * Promoted through block " + (cur - 1));
            }
            _closeReceived = true;
            _dataLock.notifyAll();
        }
    }

    /**
     * <p>Accepts a newly received message block.
     * <p>
     * If the message is next in sequence, it's added to the ready list and contiguous out-of-order
     * messages are promoted.
     * <p>
     * A null payload is normalised to the empty sentinel before anything reads
     * it. {@link Packet#getPayload()} is documented as
     * possibly null, and a null stored in the out-of-order map is worse than no
     * entry at all: the promotion loop reads a null value as "nothing buffered
     * here" and stops, leaving every later block unreadable, and both teardown
     * paths dereference the map's values and throw on a null one.
     *
     * @param messageId The message sequence ID
     * @param payload The message payload, null for a block with no bytes
     * @return true if the message was new, false if a duplicate
     */
    public boolean messageReceived(long messageId, ByteArray payload) {
        if (payload == null) {
            payload = DUMMY_BA;
        }
        if (_log.shouldDebug()) {
            _log.debug("Received message ID " + messageId + ", length: " + payload.getValid());
        }

        synchronized (_dataLock) {
            if (messageId <= _highestReadyBlockId) {
                _log.infoThrottled("streaming-duplicate-message-id",
                                   "Ignored duplicate message ID " + messageId + " -> Already ready");
                return false;
            }

            if (messageId > _highestBlockId) {
                _highestBlockId = messageId;
            }

            if (messageId == _highestReadyBlockId + 1) {
                if (!_locallyClosed.get() && payload.getValid() > 0) {
                    _readyDataBlocks.addLast(payload);
                    _readyDataSize += payload.getValid();
                }
                _highestReadyBlockId = messageId;

                long cur = _highestReadyBlockId + 1;
                ByteArray ba;
                while ((ba = _notYetReadyBlocks.remove(cur)) != null) {
                    _notYetReadySize -= ba.getValid();
                    if (ba.getData() != null && ba.getValid() > 0) {
                        _readyDataBlocks.addLast(ba);
                        _readyDataSize += ba.getValid();
                    }
                    if (_log.shouldDebug()) {
                        _log.debug("Promoted out-of-order block " + cur + " to ready");
                    }
                    cur++;
                    _highestReadyBlockId++;
                }
                noteBuffered();
                _dataLock.notifyAll();
            } else {
                // A retransmit of a block we are already holding must not replace
                // the payload on the map, and must not be counted as new traffic.
                if (_notYetReadyBlocks.containsKey(messageId)) {
                    _log.infoThrottled("streaming-duplicate-message-id",
                                       "Ignored duplicate message ID " + messageId + " -> Already buffered");
                    return false;
                }
                if (_locallyClosed.get()) {
                    _log.infoThrottled("streaming-out-of-order-closed",
                                       "Received out-of-order message ID " + messageId +
                                       " on a closed stream -> Payload discarded");
                    _notYetReadyBlocks.put(messageId, DUMMY_BA);
                } else {
                    _log.infoThrottled("streaming-out-of-order",
                                       "Received out-of-order message ID " + messageId + " -> Buffered");
                    _notYetReadyBlocks.put(messageId, payload);
                    _notYetReadySize += payload.getValid();
                }
            }
        }
        return true;
    }

    /**
     * <p>Reads a single byte from the stream.
     *
     * @return the next byte (0-255), or -1 on EOF
     * @throws IOException if stream is closed or read fails
     */
    @Override
    public int read() throws IOException {
        int read = read(_oneByte, 0, 1);
        if (read <= 0) {
            return -1;
        }
        return _oneByte[0] & 0xFF;
    }

    /**
     * <p>Reads bytes into the given array.
     * Throws SocketTimeoutException on timeout.
     *
     * @param target byte array to read into
     * @return number of bytes read, or -1 on EOF
     * @throws IOException if stream is closed or read fails
     */
    @Override
    public int read(byte[] target) throws IOException {
        return read(target, 0, target.length);
    }

    /**
     * <p>Reads up to {@code length} bytes into the {@code target} array at {@code offset}.
     * Blocks until data is available or timeout occurs.
     * <p>The lock is held only during state checks, waits, and index updates.
     * The actual {@link System#arraycopy} is performed outside the synchronized
     * block to reduce contention with the receive thread ({@link #messageReceived}).
     * This is safe because {@link ByteArray} payloads are immutable once stored.
     *
     * @param target byte array to read into
     * @param offset offset in array to start writing
     * @param length number of bytes to read
     * @return number of bytes read, or -1 on EOF
     * @throws IOException if stream is closed or read fails
     * @throws NullPointerException if target is null
     * @throws IndexOutOfBoundsException if offset or length are negative or the
     *                                   range does not fit in target
     */
    @Override
    public int read(byte[] target, int offset, int length) throws IOException {
        // Checked before anything blocks: a bad range must fail at once rather
        // than after waiting out the read timeout. offset > target.length - length
        // rather than offset + length > target.length, which overflows for a huge
        // length.
        if (target == null)
            throw new NullPointerException("Buffer is null");
        if (offset < 0 || length < 0 || offset > target.length - length)
            throw new IndexOutOfBoundsException();
        if (length == 0)
            return 0;

        int readTimeout = _readTimeout;
        long expiration = readTimeout > 0 ? System.currentTimeMillis() + readTimeout : -1;
        boolean shouldDebug = _log.shouldDebug();

        // Phase 1: wait for data under lock
        synchronized (_dataLock) {
            if (_locallyClosed.get()) {
                throw new IOException("Input stream closed");
            }
            throwAnyError();

            while (_readyDataBlocks.isEmpty()) {
                if (_locallyClosed.get()) {
                    throw new IOException("Input stream closed");
                }
                if (_closeReceived && _notYetReadyBlocks.isEmpty()) {
                    _log.infoThrottled("streaming-eof-close-received",
                        "Close received, EOF at " + _readTotal + " bytes read");
                    return -1;
                }
                try {
                    if (readTimeout < 0) {
                        if (shouldDebug) {_log.debug("Waiting indefinitely for data");}
                        _dataLock.wait();
                        throwAnyError();
                    } else if (readTimeout > 0) {
                        if (shouldDebug) {_log.debug("Waiting up to " + readTimeout + "ms for data");}
                        _dataLock.wait(readTimeout);
                        throwAnyError();

                        if (_readyDataBlocks.isEmpty()) {
                            long remaining = expiration - System.currentTimeMillis();
                            if (remaining <= 0) {
                                _log.infoThrottled("streaming-read-timed-out",
                                    "Read timed out after " + readTimeout +
                                    "ms with " + _readTotal + " bytes read");
                                throw new SocketTimeoutException("Read timed out");
                            }
                            readTimeout = (int) remaining;
                        }
                    } else {
                        return 0; // non-blocking
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Interrupted during read");
                }
            }
        }

        // Phase 2: copy data — lock held only for index updates
        int totalRead = 0;
        while (totalRead < length) {
            ByteArray cur;
            int toRead;
            byte[] data;
            int srcOffset;
            boolean blockConsumed;
            int blockSize;

            synchronized (_dataLock) {
                if (_readyDataBlocks.isEmpty()) {
                    return totalRead;
                }
                cur = _readyDataBlocks.peekFirst();
                int available = cur.getValid() - _readyDataBlockIndex;
                toRead = Math.min(available, length - totalRead);
                data = cur.getData();
                srcOffset = cur.getOffset() + _readyDataBlockIndex;
                blockConsumed = (_readyDataBlockIndex + toRead >= cur.getValid());
                blockSize = cur.getValid();
                _readyDataBlockIndex += toRead;
                totalRead += toRead;
                _readTotal += toRead;
                if (blockConsumed) {
                    _readyDataSize -= blockSize;
                    _readyDataBlockIndex = 0;
                    _readyDataBlocks.pollFirst();
                    // Blocks still waiting on a gap hold the buffer, so the
                    // reader has not emptied it and the cap must not drop under
                    // what that data needs.
                    if (_readyDataBlocks.isEmpty() && _notYetReadySize == 0) {
                        decayBuffer();
                    }
                }
            }
            // arraycopy outside the lock — ByteArray data is immutable
            System.arraycopy(data, srcOffset, target, offset + totalRead - toRead, toRead);

            if (shouldDebug) {
                _log.debug("Read " + toRead + " bytes from block of " + blockSize);
            }
        }
        return totalRead;
    }

    /**
     * <p>Returns an estimate of bytes readily available to read without blocking.
     *
     * @return number of bytes available for reading
     * @throws IOException if stream is closed or error occurred
     */
    @Override
    public int available() throws IOException {
        synchronized (_dataLock) {
            if (_locallyClosed.get()) {
                throw new IOException("Input stream closed");
            }
            throwAnyError();
            return Math.max(0, _readyDataSize - _readyDataBlockIndex);
        }
    }

    /**
     * <p>Returns the current read timeout in milliseconds.
     * -1 means block indefinitely, 0 means non-blocking.
     *
     * @return read timeout in ms
     */
    public int getReadTimeout() {
        return _readTimeout;
    }

    /**
     * <p>Read timeout in milliseconds.
     * -1 means block indefinitely, 0 means non-blocking.
     *
     * @param timeout new read timeout
     */
    public void setReadTimeout(int timeout) {
        if (_log.shouldDebug()) {
            _log.debug("Changing read timeout from " + _readTimeout + " to " + timeout);
        }
        _readTimeout = timeout;
    }

    /**
     * <p>Closes the stream, clears all buffered data, and marks the stream as locally closed.
     * Subsequent reads will throw IOException.
     */
    @Override
    public void close() {
        synchronized (_dataLock) {
            if (_log.shouldDebug()) {
                _log.debug("close(): ready blocks: " + _readyDataBlocks.size()
                        + "; not ready blocks: " + _notYetReadyBlocks.size()
                        + "; highest ready block: " + _highestReadyBlockId);
            }

            _readyDataBlocks.clear();
            _readyDataSize = 0;
            for (ByteArray ba : _notYetReadyBlocks.values()) {
                ba.setData(null);
            }
            _notYetReadySize = 0;
            _locallyClosed.set(true);
            _dataLock.notifyAll();
        }
    }

    /**
     * <p>Records a stream error and marks the stream as locally closed.
     * Wakes up any waiting threads.
     *
     * @param ioe The IOException that occurred
     */
    void streamErrorOccurred(IOException ioe) {
        synchronized (_dataLock) {
            if (_streamError == null) {
                _streamError = ioe;
            }
            _locallyClosed.set(true);
            _dataLock.notifyAll();
        }
    }

    /**
     * <p>Throws any stored stream error and clears it.
     *
     * @throws IOException if a stream error has occurred
     */
    private void throwAnyError() throws IOException {
        IOException error = _streamError;
        if (error != null) {
            _streamError = null;
            IOException wrapped = new IOException("Input stream error");
            wrapped.initCause(error);
            throw wrapped;
        }
    }
}

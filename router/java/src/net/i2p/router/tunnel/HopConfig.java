package net.i2p.router.tunnel;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.SessionKey;
import net.i2p.data.TunnelId;

/**
 * <p>Defines the general configuration for a hop in a tunnel.
 * <p>
 * This is used for both participating tunnels and tunnels we create.
 * Data only stored for tunnels we create should be in
 * TunnelCreatorConfig to save space.
 */
public class HopConfig {
    /** <p>The tunnel id we receive on. */
    private TunnelId _receiveTunnel;
    /** <p>The router we receive from. */
    private Hash _receiveFrom;
    /** <p>The tunnel id we send on. */
    private TunnelId _sendTunnel;
    /** <p>The router we send to. */
    private Hash _sendTo;
    /** <p>The layer key for the decryption. */
    private SessionKey _layerKey;
    /** <p>The initialization vector key. */
    private SessionKey _ivKey;
    /** <p>When the tunnel was created. */
    private long _creation;
    /** <p>When the tunnel expires. */
    private long _expiration;

    /**
     * <p>Messages processed so far. An int rather than a long to save
     * space, two billion messages of 1KB per 10 minutes is 3 GBps in
     * one tunnel, and the lock-free access keeps the pumped-message
     * counters off the monitor contended by every participating tunnel.
     */
    private final AtomicInteger _messagesProcessed = new AtomicInteger();
    /** <p>Old messages processed so far. */
    private volatile int _oldMessagesProcessed;
    /**
     * <p>Bytes taken off this tunnel by us, counted where the hop received the
     * message. Kept apart from the message count because a hop is paid in bandwidth,
     * not in messages: the transit rate stat has always been synthesised as messages
     * times 1024, which is wrong for every message that is not exactly one kilobyte.
     * A LongAdder because this is the pumped-message path.
     *
     * @since 0.9.72+
     */
    private final LongAdder _bytesIn = new LongAdder();
    /**
     * <p>Bytes we put onto this tunnel, counted where the hop queued the message.
     *
     * @since 0.9.72+
     */
    private final LongAdder _bytesOut = new LongAdder();
    /** <p>Baseline of {@link #_bytesIn} at the previous stats sample. */
    private volatile long _oldBytesIn;
    /** <p>Baseline of {@link #_bytesOut} at the previous stats sample. */
    private volatile long _oldBytesOut;
    /** <p>Allocated bandwidth, in KBps. */
    private volatile int _allocatedBW;

    /** <p>Creates a new HopConfig with default values. */
    public HopConfig() {
        _creation = -1;
        _expiration = -1;
    }

    /**
     * <p>What tunnel ID are we receiving on? (0 if uninitialized).
     *
     * @return the receive tunnel ID or 0
     */
    public long getReceiveTunnelId() { return (_receiveTunnel != null) ? _receiveTunnel.getTunnelId() : 0; }

    /**
     * <p>What tunnel ID are we receiving on? (null if uninitialized).
     *
     * @return the receive tunnel or null
     */
    public TunnelId getReceiveTunnel() {
        return _receiveTunnel;
    }

    /**
     * <p>The tunnel ID to receive messages on.
     *
     * @param id the tunnel ID
     */
    public void setReceiveTunnelId(TunnelId id) { _receiveTunnel = id; }

    /**
     * <p>The receive tunnel ID, from 1 to 0xffffffff.
     *
     * @param id 1 to 0xffffffff
     * @throws IllegalArgumentException if less than or equal to zero or greater than max value
     * @since 0.9.48
     */
    public void setReceiveTunnelId(long id) { _receiveTunnel = new TunnelId(id); }

    /**
     * <p>What is the previous peer in the tunnel (null if gateway)?
     *
     * @return the hash of the peer we receive from, or null at the gateway
     */
    public Hash getReceiveFrom() { return _receiveFrom; }

    /**
     * <p>Do not set for gateway.
     *
     * @param from the previous peer hash
     */
    public void setReceiveFrom(Hash from) { _receiveFrom = from; }

    /**
     * <p>What is the next tunnel ID we are sending to? (0 if endpoint).
     *
     * @return the send tunnel ID or 0
     */
    public long getSendTunnelId() { return (_sendTunnel != null) ? _sendTunnel.getTunnelId() : 0; }

    /**
     * <p>What is the next tunnel ID we are sending to? (null if endpoint).
     *
     * @return the send tunnel or null
     */
    public TunnelId getSendTunnel() {
        return _sendTunnel;
    }

    /**
     * <p>The tunnel ID to send messages through.
     * Do not set for endpoint.
     *
     * @param id the tunnel ID
     * @since 0.9.48
     */
    public void setSendTunnelId(TunnelId id) { _sendTunnel = id; }

    /**
     * <p>The send tunnel ID, from 1 to 0xffffffff.
     * Do not set for endpoint.
     *
     * @param id 1 to 0xffffffff
     * @throws IllegalArgumentException if less than or equal to zero or greater than max value
     * @since 0.9.48
     */
    public void setSendTunnelId(long id) { _sendTunnel = new TunnelId(id); }

    /**
     * <p>What is the next peer in the tunnel (null if endpoint)?
     *
     * @return the hash of the peer we send to, or null at the endpoint
     */
    public Hash getSendTo() { return _sendTo; }

    /**
     * <p>Do not set for endpoint.
     *
     * @param to the next peer hash
     */
    public void setSendTo(Hash to) { _sendTo = to; }

    /**
     * <p>What key encrypts the layer before passing it on?
     *
     * @return the layer session key, or null if this hop does not relay layers
     */
    public SessionKey getLayerKey() { return _layerKey; }

    /**
     * <p>The key to encrypt the layer with before passing it on.
     *
     * @param key the layer session key applied to relayed layer messages
     */
    public void setLayerKey(SessionKey key) { _layerKey = key; }

    /**
     * <p>What key encrypts the preIV before passing it on?
     *
     * @return the IV session key, or null if this hop does not relay IVs
     */
    public SessionKey getIVKey() { return _ivKey; }

    /**
     * <p>The key to encrypt the IV with before passing it on.
     *
     * @param key the IV session key applied to relayed pre-IV messages
     */
    public void setIVKey(SessionKey key) { _ivKey = key; }

    /**
     * <p>When does this tunnel expire (in ms since the epoch)?
     *
     * @return the expiration time in milliseconds since the epoch
     */
    public long getExpiration() { return _expiration; }

    /**
     * <p>The tunnel expiration time, in ms since the epoch.
     *
     * @param when the expiration time in milliseconds since the epoch
     */
    public void setExpiration(long when) { _expiration = when; }

    /**
     * <p>When was this tunnel created (in ms since the epoch)?
     *
     * @return the creation time in milliseconds since the epoch
     */
    public long getCreation() { return _creation; }

    /**
     * <p>The tunnel creation time, in ms since the epoch.
     *
     * @param when the creation time in milliseconds since the epoch
     */
    public void setCreation(long when) { _creation = when; }

    /**
     * <p>The bandwidth allocated for this hop.
     *
     * @return the bandwidth in Bps
     * @since 0.9.66
     */
    public int getAllocatedBW() {
        return _allocatedBW;
    }

    /**
     * <p>The bandwidth allocated for this hop.
     *
     * @param bw the bandwidth in Bps
     * @since 0.9.66
     */
    public void setAllocatedBW(int bw) {
        _allocatedBW = bw;
    }

    /**
     * <p>Take note of a message being pumped through this tunnel.
     * "processed" is for incoming and "sent" is for outgoing (could be dropped in between).
     */
    public void incrementProcessedMessages() { _messagesProcessed.incrementAndGet(); }

    /**
     * <p>The messages processed so far.
     *
     * @return the count of processed messages
     */
    public int getProcessedMessagesCount() { return _messagesProcessed.get(); }

    /**
     * <p>This returns the number of processed messages since
     * the last time getAndResetRecentMessagesCount() was called.
     * As of 0.9.23, does NOT reset the count, see getAndResetRecentMessagesCount().
     * @return the recent messages count
     */
    public int getRecentMessagesCount() {
        return _messagesProcessed.get() - _oldMessagesProcessed;
    }

    /**
     * <p>This returns the number of processed messages since the last time this was called,
     * and resets the count. It should only be called by code that updates the router stats.
     * See {@link net.i2p.router.tunnel.TunnelDispatcher#updateParticipatingStats}.
     * <p>
     * The counter is sampled once so the returned delta and the stored baseline
     * refer to the same read; a concurrent increment lands in the next window.
     *
     * @return the number of messages processed since the previous call
     * @since 0.9.23
     */
    int getAndResetRecentMessagesCount() {
        int cur = _messagesProcessed.get();
        int rv = cur - _oldMessagesProcessed;
        _oldMessagesProcessed = cur;
        return rv;
    }

    /**
     * <p>Take note of bytes crossing this tunnel, in one direction.
     * <p>Every caller already holds the size: the hop that received the message has
     * the fragment length, the hop that queued it has the message size. Recording it
     * is what lets the transit rate stats report bytes instead of multiplying a
     * message count by 1024.
     *
     * @param bytes the bytes that crossed, 0 or less is ignored
     * @param inbound true for bytes taken off this tunnel by us, false for bytes we
     *                put onto it
     * @since 0.9.72+
     */
    public void incrementProcessedBytes(int bytes, boolean inbound) {
        if (bytes > 0) {
            if (inbound) {
                _bytesIn.add(bytes);
            } else {
                _bytesOut.add(bytes);
            }
        }
    }

    /**
     * <p>The bytes taken off this tunnel by us since it was built.
     *
     * @return the received bytes, never negative
     * @since 0.9.72+
     */
    public long getProcessedBytesIn() { return _bytesIn.sum(); }

    /**
     * <p>The bytes we put onto this tunnel since it was built.
     *
     * @return the sent bytes, never negative
     * @since 0.9.72+
     */
    public long getProcessedBytesOut() { return _bytesOut.sum(); }

    /**
     * <p>The bytes in and out since the previous call, and moves the baseline
     * forward, the same sampling rule as
     * {@link #getAndResetRecentMessagesCount()}. Each counter is read once so the
     * returned delta and the stored baseline refer to the same read; a concurrent
     * increment lands in the next window.
     *
     * @return a two-element array, {received bytes, sent bytes}
     * @since 0.9.72+
     */
    long[] getAndResetRecentBytesCount() {
        long in = _bytesIn.sum();
        long out = _bytesOut.sum();
        long[] rv = {in - _oldBytesIn, out - _oldBytesOut};
        _oldBytesIn = in;
        _oldBytesOut = out;
        return rv;
    }

    /**
     * <p>Compact one-line hop identifier for log output: the next peer to
     * send to. No message counts or expiration, no newlines.
     *
     * @return the next-hop identifier, or "local hop" for the final hop
     * @since 0.9.71+
     */
    public String toShortString() {
        return _sendTo != null ? "to [" + _sendTo.toShortBase64() + ']' : "local hop";
    }

    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(256);
        buf.append(_sendTo != null ? " to: [" + _sendTo.toShortBase64() + "]" : "");
        int messagesProcessed = getProcessedMessagesCount();
        if (messagesProcessed > 0) {
            if (messagesProcessed > 1) {buf.append(" (").append(messagesProcessed).append(" messages processed)");}
            else {buf.append(" (").append(messagesProcessed).append(" message processed)");}
        }
        buf.append("\n* Expires: ").append(DataHelper.formatTime(_expiration));
        return buf.toString();
    }

}

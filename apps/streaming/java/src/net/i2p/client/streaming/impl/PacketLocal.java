package net.i2p.client.streaming.impl;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.I2PAppContext;
import net.i2p.client.I2PSession;
import net.i2p.client.streaming.I2PSocketException;
import net.i2p.data.ByteArray;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.SigningPrivateKey;
import net.i2p.util.ByteCache;
import net.i2p.util.Log;

/**
 * <p>This is the class used for outbound packets.
 * <p>
 * coordinate local attributes about a packet - send time, ack time, number of
 * retries, etc.
 */
class PacketLocal extends Packet implements MessageOutputStream.WriteStatus {
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the local packet record. */
    private final Log _log;
    /** <p>The connection the packet was sent on. */
    private final Connection _connection;
    /** <p>The peer the packet was sent to. */
    private final Destination _to;
    /** <p>When the packet was created. */
    private final long _createdOn;
    /** <p>Times the packet has been sent. */
    private final AtomicInteger _numSends = new AtomicInteger();
    /** <p>Resend attempts triggered by a router soft failure (NO_TUNNELS / EXPIRED / LOCAL). */
    private final AtomicInteger _numSoftResends = new AtomicInteger();
    /**
     * <p>Tail loss probes of this packet. A probe is a re-send, so it lands in
     * {@link #_numSends}, but it is a loss *hypothesis* raised by the PTO timer,
     * not a retransmit of confirmed loss, and it fires routinely on a healthy
     * connection. Keep it counted separately so the SYN-phase logic can tell a
     * peer that is not answering from a peer whose probe simply arrived.
     */
    private final AtomicInteger _numTlpProbes = new AtomicInteger();
    /** <p>When the packet was last sent. */
    private volatile long _lastSend;
    /** <p>When the packet was acked, 0 while unacked. */
    private long _acceptedOn;
    /** <p>LOCKING: this. */
    private long _ackOn;
    /** <p>When the packet was cancelled, 0 while active. */
    private long _cancelledOn;
    /** <p>Nacks received for the packet. */
    private final AtomicInteger _nackCount = new AtomicInteger();
    /** <p>True once the packet was retransmitted. */
    private volatile boolean _retransmitted;
    /**
     * <p>True once a NACK storm for this packet has been declined. One decision per
     * packet: the peer keeps NACKing while the packet is unacked, and re-deciding on
     * every one of those made {@code stream.fastRetransmitDeclined} track the
     * peer's NACK rate instead of our choices — one live packet NACKed 47 times
     * contributed 45 of them.
     */
    private volatile boolean _declineDecided;
    /** <p>Timeout used waiting for the packet's ack. */
    private volatile int _timeout;
    /** <p>Whether this packet has been enqueued for I2CP send. */
    private volatile boolean _enqueued;

    /**
     * <p>Constructor for a packet not bound to a connection.
     *
     * @param ctx the router context
     * @param to the remote destination the packet is addressed to
     * @param session the session used to send the packet
     */
    public PacketLocal(I2PAppContext ctx, Destination to, I2PSession session) {
        super(session);
        _context = ctx;
        _createdOn = ctx.clock().now();
        _log = ctx.logManager().getLog(PacketLocal.class);
        _to = to;
        _connection = null;
        _lastSend = -1;
        _cancelledOn = -1;
    }

    /**
     * <p>Constructor for a packet bound to a connection.
     *
     * @param ctx the router context
     * @param to the remote destination the packet is addressed to
     * @param con the connection the packet is sent over
     */
    public PacketLocal(I2PAppContext ctx, Destination to, Connection con) {
        super(con.getSession());
        _context = ctx;
        _createdOn = ctx.clock().now();
        _log = ctx.logManager().getLog(PacketLocal.class);
        _to = to;
        _connection = con;
        _lastSend = -1;
        _cancelledOn = -1;
    }

    /**
     * <p>This sets the from field in the packet to the Destination for the session
     * provided in the constructor.
     * This also sets flag FLAG_FROM_INCLUDED.
     * Also, as of 0.9.39, sets the offline signing data if supported by the session.
     *
     * @since 0.9.39 moved from super
     */
    public void setOptionalFrom() {
        setFlag(FLAG_FROM_INCLUDED);
        _optionFrom = _session.getMyDestination();
        if (_session.isOffline()) {
            setFlag(FLAG_SIGNATURE_OFFLINE);
            _transientExpires = _session.getOfflineExpiration();
            _transientSigningPublicKey = _session.getTransientSigningPublicKey();
            _offlineSignature = _session.getOfflineSignature();
        }
    }

    /**
     * <p>The peer this packet was sent to.
     *
     * @return the peer's destination
     */
    public Destination getTo() { return _to; }

    /**
     * <p>Whether this packet should be signed.
     * @return true if this packet should be signed
     */
    public boolean shouldSign() {
        return isFlagSet(FLAG_SIGNATURE_INCLUDED |
                         FLAG_SYNCHRONIZE |
                         FLAG_CLOSE |
                         FLAG_ECHO);
    }

    /**
     * <p>Read the router clock time at which this packet was created.
     * @return the time this packet was created
     */
    public long getCreatedOn() { return _createdOn; }

    /**
     * <p>Lifetime of this packet.
     * @return the lifetime of this packet in ms
     */
    public long getLifetime() { return _context.clock().now() - _createdOn; }

    /**
     * <p>Increment the number of times this packet has been sent.
     */
    public void incrementSends() {
        _numSends.incrementAndGet();
        _lastSend = _context.clock().now();
    }

    /**
     * <p>Record that this packet was ACKed.
     */
    public void ackReceived() {
        final long now = _context.clock().now();
        synchronized (this) {
            if (_ackOn <= 0)
                _ackOn = now;
            releasePayload();
            notifyAll();
        }
    }

    /**
     * <p>Return the payload to the shared pool instead of letting it GC.
     * Only returns buffers that came from the MAX_PAYLOAD_SIZE pool;
     * zero-length or other-size payloads fall through to default no-op.
     * <p>
     * Synchronized on this packet, the same monitor {@code writeReleased()} and
     * the send path's serialize take, so the buffer cannot go back to the pool
     * while a copy of it is in flight.
     */
    @Override
    public synchronized void releasePayload() {
        ByteArray payload = getPayload();
        if (payload != null && payload.getData().length == Packet.MAX_PAYLOAD_SIZE) {
            setPayload(null);
            // The next owner overwrites exactly the bytes it reads (buildPacket's
            // arraycopy covers its valid size, writePacket reads only that range),
            // so skip the 32KiB memset on return to the pool
            getPayloadCache().release(payload, false);
        }
    }

    /**
     * <p>Shared outbound payload cache (MAX_PAYLOAD_SIZE buffers).
     * Must match the cache in {@link ConnectionDataReceiver}._payloadCache.
     *
     * @return the static cache of outbound payload buffers
     */
    static ByteCache getPayloadCache() {
        return _payloadCache;
    }

    /** <p>Cache supplying the payload buffers. */
    private static final ByteCache _payloadCache = ByteCache.getInstance(128, Packet.MAX_PAYLOAD_SIZE);

    /**
     * <p>Record that this packet was cancelled.
     * <p>Logs nothing of its own. Every caller that cancels a packet logs why -
     * the SYN give-up, the resend caps, the teardown at
     * {@code Connection.ResendPacketEvent.retransmit()} - and this row repeated
     * the packet's two-line description beside that row: 2,600 of them in one
     * 55-minute window, none of them naming a reason. The one caller that had no
     * row of its own, {@code Connection.killOutstandingPackets()}, now reports
     * the whole batch in one line.
     */
    public void cancelled() {
        synchronized (this) {
            _cancelledOn = _context.clock().now();
            releasePayload();
            notifyAll();
        }
    }

    /**
     * <p>How long after packet creation was it acked?
     * @return how long after packet creation the packet was ACKed in ms
     */
    public synchronized int getAckTime() {
        if (_ackOn <= 0)
            return -1;
        else
            return (int)(_ackOn - _createdOn);
    }

    /**
     * <p>RTT sample for an ACKed packet: time between its last transmission and
     * its ACK.
     * <p>Unlike {@link #getAckTime} (which measures lifetime since creation
     * and is used for the {@code stream.sendsBeforeAck} stat), this excludes
     * queueing delay: a packet may sit in the outbound queue (pacing, choke,
     * slow tunnel) long after creation, and folding that delay into the RTT
     * sample inflates SRTT and pins RTO at its ceiling exactly when recovery
     * is needed. Per RFC 6298 section 3, only packets sent once are valid RTT
     * samples; callers gate on {@link #getNumSends} &lt;= 1 before trusting
     * the value.
     *
     * @return the RTT sample in ms, or -1 if the packet was never sent or
     * never ACKed
     * @since 0.9.71+
     */
    public synchronized int getRttTime() {
        if (_ackOn <= 0)
            return -1;
        return (int) rttSample(_ackOn, _lastSend);
    }

    /**
     * <p>Pure RTT sample computation: ACK time minus last transmission time.
     * <p>The sample is only meaningful when the packet was transmitted exactly
     * once (RFC 6298 section 3); resend bookkeeping is left to the caller so
     * this helper stays testable without router context.
     *
     * @param ackOn time the packet was ACKed in ms since epoch
     * @param lastSend time of the last transmission in ms since epoch
     * @return the RTT sample in ms, or -1 if either time is unknown (&lt;= 0)
     * @since 0.9.71+
     */
    static long rttSample(long ackOn, long lastSend) {
        if (ackOn <= 0 || lastSend <= 0)
            return -1;
        return ackOn - lastSend;
    }

    /**
     * <p>Number of times sent.
     * @return the number of times this packet has been sent
     */
    public int getNumSends() { return _numSends.get(); }

    /**
     * <p>Record a resend that was triggered by a router soft failure.  Soft
     * failures (NO_TUNNELS / EXPIRED / LOCAL) mean the packet was never put
     * on the tunnel fabric, so the attempt should not consume the hard
     * retransmit budget (see {@link net.i2p.client.streaming.impl.Connection#hardResendBudgetExceeded}).
     *
     * @since 0.9.71+
     */
    public void incrementSoftResends() {
        _numSoftResends.incrementAndGet();
    }

    /**
     * <p>Number of send attempts that were router soft failures.
     *
     * @return the number of soft-failure-triggered resends
     * @since 0.9.71+
     */
    public int getNumSoftResends() { return _numSoftResends.get(); }

    /**
     * <p>Record a tail loss probe of this packet. A probe re-sends the packet, so
     * it is included in {@link #getNumSends()}; this counter lets a caller
     * subtract it back out and count only real retransmits.
     *
     * @since 0.9.72+
     */
    public void incrementTlpProbes() {
        _numTlpProbes.incrementAndGet();
    }

    /**
     * <p>Number of tail loss probes sent for this packet.
     *
     * @return the number of PTO-timer probes, never negative
     * @since 0.9.72+
     */
    public int getNumTlpProbes() { return _numTlpProbes.get(); }

    /**
     * <p>Time of the last send.
     * @return the time of the last send, or -1 if never sent
     */
    public long getLastSend() { return _lastSend; }

    /**
     * <p>Read the connection this packet is bound to.
     * @return the bound connection, or null if not bound
     */
    public Connection getConnection() { return _connection; }

    /**
     * <p>Count a NACK for this packet, and on the
     * {@link Connection#FAST_RETRANSMIT_THRESHOLD}th one ask for a fast
     * retransmit, provided the retransmit timer has demonstrably not already
     * fired: the packet must have been in flight long enough for the NACK to be
     * about that send ({@link Connection#nackTrustFlightMs(long)}), and only the
     * first such NACK storm triggers it.
     * The retransmit is a no-op unless this is the lowest unacked packet
     * (see Connection.ResendPacketEvent).
     * <p>A declined storm does not leave the packet to the connection's RTO: its
     * own resend is armed for the moment the NACK would be trusted
     * ({@link Connection#nackDeclineWaitMs(long, long)}), so a wrong decline costs
     * the trust floor, not a full timer.
     */
    public void incrementNACKs() {
        final int cnt = _nackCount.incrementAndGet();
        // Read the connection once: it is cleared when the connection goes away,
        // and the guard below has to cover the newResendPacketEvent() call as
        // well as the RTT read, not just the read.
        final Connection con = _connection;
        final long flight = _lastSend > 0 ? _context.clock().now() - _lastSend : -1;
        final long rtt = con != null ? con.getOptions().getRTT() : 0;
        if (!isNackStorm(cnt, _retransmitted, _declineDecided, con != null)) {return;}
        if (Connection.nackIsLossEvidence(flight, rtt)) {
            _retransmitted = true;
            con.newResendPacketEvent(this).fastRetransmit();
            // Counted as well as logged: the decision is the single most
            // consequential one in loss recovery, and both outcomes have to be
            // readable in the standard log setup, not only the one that fired.
            _context.statManager().addRateData("stream.fastRetransmit", 1);
            _log.infoThrottled("streaming-fast-retransmit",
                               streamTag() + " -> Fast retransmit on the NACK storm" +
                               "\n* NACKs: " + cnt + " * Since send: " +
                               DataHelper.formatDuration(flight) +
                               " * NACK floor: " + Connection.nackTrustFlightMs(rtt) + "ms");
        } else {
            // Its own throttle key: a run of untrusted storms must not be able to
            // silence the accepts, and the decline is the half of the decision the
            // stats alone cannot explain - they say how many were refused, this
            // says against what floor.
            _declineDecided = true;
            long wait = Connection.nackDeclineWaitMs(flight, rtt);
            if (wait >= 0) {
                con.newResendPacketEvent(this).delayedRetransmit(wait);
            }
            _context.statManager().addRateData("stream.fastRetransmitDeclined", 1);
            _log.infoThrottled("streaming-fast-retransmit-declined",
                               streamTag() + " -> NACK storm not trusted as loss evidence" +
                               "\n* NACKs: " + cnt + " * Since send: " +
                               DataHelper.formatDuration(flight) +
                               " * NACK floor: " + Connection.nackTrustFlightMs(rtt) +
                               "ms" + declineRetrySuffix(wait));
        }
    }

    /**
     * <p>Pure decision: the log segment that says what a decline does next, so the
     * row reports the packet's fate and not only that it was refused.
     *
     * @param waitMs the delay before the armed resend fires, or -1 when nothing was
     *               armed because the packet has not been written yet
     * @return the segment to append, including its separator
     * @since 0.9.72+
     */
    static String declineRetrySuffix(long waitMs) {
        if (waitMs < 0) {return " * Retry: left to the queued send";}
        return " * Retry in: " + DataHelper.formatDuration(waitMs);
    }

    /**
     * <p>Pure decision: is this NACK one of a storm the fast-retransmit decision
     * has to be made about?
     * <p>Below {@link Connection#FAST_RETRANSMIT_THRESHOLD} there is nothing to
     * decide, and the old code logged "not resending on the NACK storm" for the
     * first and second NACK of a packet, about a storm that had not happened. A
     * packet already fast-retransmitted, one whose decline has already been made
     * and acted on, or one whose connection has gone, is not a decision either - and
     * none of the four is counted in {@code stream.fastRetransmitDeclined}, which is
     * what keeps that stat reading as declined decisions rather than every NACK
     * received. A packet NACKed 47 times used to contribute 45 of them.
     *
     * @param nackCount NACKs for this packet so far, this one included
     * @param alreadyRetransmitted true if this packet was fast-retransmitted
     * @param declineDecided true if a NACK storm for this packet was already
     *                       declined and its outcome acted on
     * @param hasConnection true while the packet is still bound to a connection
     * @return true when the fast-retransmit decision must be made now
     * @since 0.9.72+
     */
    static boolean isNackStorm(int nackCount, boolean alreadyRetransmitted,
                               boolean declineDecided, boolean hasConnection) {
        return nackCount >= Connection.FAST_RETRANSMIT_THRESHOLD &&
               !alreadyRetransmitted && !declineDecided && hasConnection;
    }

    /**
     * <p>Warning: This is different than getNacks() in super.
     *
     * @return Number of times this packet has been nacked
     */
    public int getNACKs() { return _nackCount.get(); }

    /**
     * <p>Used by {@link PacketQueue} to feed an expiration to the router.
     *
     * @return time from now, not absolute time. May be zero if unset.
     * @since 0.9.46
     */
    public int getTimeout() { return _timeout; }

    /**
     * <p>Timeout for this packet.
     * @param timeout time from now, not absolute time
     * @since 0.9.46
     */
    public void setTimeout(int timeout) { _timeout = timeout; }

    /**
     * <p>Sign and write the packet to the buffer (starting at the offset) and return
     * the number of bytes written.
     *
     * @param buffer data to be written
     * @param offset starting point in the buffer
     * @return Count of bytes written
     * @throws IllegalStateException if the offline signature has expired, or
     *                               if signing the packet failed
     * @since 0.9.20 moved from Packet
     */
    public int writeSignedPacket(byte[] buffer, int offset) throws IllegalStateException {
        if (isFlagSet(FLAG_SIGNATURE_OFFLINE) && _transientExpires < _context.clock().now()) {
            throw new IllegalStateException("Offline signature expired " + DataHelper.formatTime(_transientExpires));
        }
        setFlag(FLAG_SIGNATURE_INCLUDED);
        SigningPrivateKey key = _session.getPrivateKey();
        int size = writePacket(buffer, offset, key.getType().getSigLen());
        _optionSignature = _context.dsa().sign(buffer, offset, size, key);
        if (_optionSignature == null)
            throw new IllegalStateException("Signature failed");
        // jump into the signed data and inject the signature where we
        // previously placed a bunch of zeroes
        int signatureOffset = offset
                              //+ 4 // sendStreamId
                              //+ 4 // receiveStreamId
                              //+ 4 // sequenceNum
                              //+ 4 // ackThrough
                              //+ 1 // resendDelay
                              //+ 2 // flags
                              //+ 2 // optionSize
                              //+ 1 // nacksSize
                              + 22;
        if (_nacks != null)
            signatureOffset += 4 * Math.min(_nacks.length, MAX_NACKS); // matches writePacket's cap
        if (isFlagSet(FLAG_DELAY_REQUESTED))
            signatureOffset += 2;
        if (isFlagSet(FLAG_FROM_INCLUDED))
            signatureOffset += _optionFrom.size();
        if (isFlagSet(FLAG_MAX_PACKET_SIZE_INCLUDED))
            signatureOffset += 2;
        if (isFlagSet(FLAG_SIGNATURE_OFFLINE)) {
            signatureOffset += 6;
            signatureOffset += _transientSigningPublicKey.length();
            signatureOffset += _offlineSignature.length();
        }
        System.arraycopy(_optionSignature.getData(), 0, buffer, signatureOffset, _optionSignature.length());
        return size;
    }

    /**
     * <p>{@inheritDoc}
     */
    @Override
    public StringBuilder formatAsString() {
        return formatAsString(true);
    }

    /**
     * <p>{@inheritDoc}
     * <p>
     * Adds what this packet keeps score of since it was sent.
     *
     * @since 0.9.72+
     */
    @Override
    protected StringBuilder formatInline() {
        StringBuilder buf = super.formatInline();
        appendDelivery(buf);
        return buf;
    }

    /**
     * <p>Appends the delivery score of this packet: how often it was NACKed and how
     * long the acknowledgement took to arrive. Shared by the two formatters so a
     * one-line description and a multi-line one cannot disagree.
     *
     * @param buf the buffer to append to
     */
    private void appendDelivery(StringBuilder buf) {
        final int nackCount = _nackCount.get();
        if (nackCount > 0)
            {buf.append(" * NACKed ").append(nackCount).append(" times");}

        synchronized(this) {
            if (_ackOn > 0)
                {buf.append(" * ACK after ").append(getAckTime()).append("ms");}
        }
    }

    /**
     * <p>{@inheritDoc}
     * <p>
     * With {@code withContext} false this drops the send count and the
     * connection pair - the caller's connection prefix already names both
     * endpoints, and the count rides in its message.
     *
     * @since 0.9.71+
     */
    @Override
    public StringBuilder formatAsString(boolean withContext) {
        StringBuilder buf = super.formatAsString(withContext);

        appendDelivery(buf);

        int numSends = _numSends.get();
        if (numSends > 1 && withContext)
            buf.append(" * Sent ").append(numSends).append(" times");

        if (withContext && isFlagSet(FLAG_SYNCHRONIZE |
                      FLAG_CLOSE |
                      FLAG_RESET)) {

            Connection con = _connection;
            if (con != null) {
                buf.append("\n* From ");
                Destination local = _session.getMyDestination();
                if (local != null)
                    buf.append("[").append(local.calculateHash().toShortBase32()).append("]");
                else
                    buf.append("[unknown]");
                buf.append(" to ");
                Destination remote = con.getRemotePeer();
                if (remote != null)
                    buf.append("[").append(remote.calculateHash().toShortBase32()).append("]");
                else
                    buf.append("[unknown]");

            }
        }
        return buf;
    }


    /**
     * <p>
     * Blocks until outbound window is not full. See {@link net.i2p.client.streaming.impl.Connection#packetSendChoke}.
     * <p>On a refusal the payload stays attached unless the packet is already
     * finished: a packet that is still unacked and uncancelled will be
     * retransmitted, and a packet retransmitted without its payload is a
     * header-only resend that silently drops the data.
     *
     * @param maxWaitMs MessageOutputStream is the only caller, generally with -1
     * @throws IOException if the connection is closed
     * @throws InterruptedException if the thread is interrupted
     */
    public void waitForAccept(int maxWaitMs) throws IOException, InterruptedException {
        long before = _context.clock().now();
        // Save packet description before any state mutation (payload release, etc.)
        // so the debug log below doesn't see torn fields.
        String packetDesc = _log.shouldDebug() ? toString() : null;
        boolean accepted = false;
        try {
            // throws IOE or IE
            accepted = _connection.packetSendChoke(maxWaitMs);
        } finally {
            if (accepted) {
                _acceptedOn = _context.clock().now();
            } else {
                _acceptedOn = -1;
                // Only a finished packet may give its buffer back. When the choke
                // times out on a live connection this packet is still in the
                // outbound queue, unacked and uncancelled, so the retransmit loop
                // re-enqueues it - and with the payload released, getPayloadSize()
                // reports 0 and the resend carries the header alone. The data is
                // gone and the peer never knows.
                if (writeReleased()) {releasePayload();}
            }
            if ( (_acceptedOn - before > 1000) && (_log.shouldDebug()) )  {
                int queued = _connection.getUnackedPacketsSent();
                int window = _connection.getOptions().getWindowSize();
                int afterQueued = _connection.getUnackedPacketsSent();
                _log.debug("Slow send slot -> Took " + DataHelper.formatDuration(_acceptedOn - before) +
                           " * Queued behind: " + ConnectionPacketHandler.packets(queued) +
                           "\n* Window size: " + window + " messages * Accepted with: " + afterQueued + " queued" +
                           (isCancelled() ? " * Cancelled after the slot" : "") +
                           "\n* " + packetDesc);
            }
        }
    }

    /**
     * <p>Block until the packet is acked from the far end.
     *
     * @param maxWaitMs maximum time to wait in ms
     * @throws IOException if the connection is reset or cancelled
     * @throws InterruptedException if the thread is interrupted
     */
    public void waitForCompletion(int maxWaitMs) throws IOException, InterruptedException {
        long expiration = _context.clock().now()+maxWaitMs;
        // Evidence-gated ACK-starvation detection. Snapshot the connection-wide
        // forward-ACK progress. If the full wait elapses with neither this packet
        // nor any other packet acknowledged, the far end has stopped ACKing
        // entirely — the classic SlowFlush signature. Fail fast with a surfaced
        // IOException instead of silently dropping the payload, which would leave
        // the caller (e.g. MessageOutputStream.flush) blocking ~120s and then
        // reporting success.
        long ackProgressAtStart = maxWaitMs > 0 ? _connection.getHighestAckedThrough() : -1;
        try {
            while (true) {
                long timeRemaining = expiration - _context.clock().now();
                if ( (timeRemaining <= 0) && (maxWaitMs > 0) ) {
                    // Write timeout reached with this packet still unacknowledged.
                    // Use the pure decision helper so the fail-fast rule is
                    // unit-testable without a live Connection (isAckStarvation).
                    if (isAckStarvation(writeSuccessful(), _connection.getHighestAckedThrough(), ackProgressAtStart)) {
                        if (_log.shouldWarn()) {
                            _log.warn(ackStarvationRow(_connection.shortLabel()) +
                                      formatAsString(false));
                        }
                        throw new IOException("disconnected (no forward ACK progress for " + maxWaitMs + "ms)");
                    }
                    break;
                }
                synchronized (this) {
                    if (_ackOn > 0) break;
                    if (!_connection.getIsConnected()) {
                        if (_connection.getResetReceived())
                            throw new I2PSocketException(I2PSocketException.STATUS_CONNECTION_RESET);
                        throw new IOException("disconnected");
                    }
                    if (_cancelledOn > 0)
                        throw new IOException("cancelled");
                    if (timeRemaining > 60*1000)
                        timeRemaining = (long) 60*1000;
                    else if (timeRemaining <= 0)
                        timeRemaining = (long) 10*1000;
                    wait(timeRemaining);
                }
            }
        } finally {
            // Payload ownership: the buffer goes back to the pool exactly once.
            // A packet that was enqueued and is neither acked nor cancelled is
            // still tracked in the outbound window and WILL be retransmitted,
            // and the ack/cancel path owns its release - releasing here would
            // leave the retransmit carrying no payload. Only take it back when
            // nothing else will: the packet never reached the queue, or it was
            // already acked/cancelled (releasePayload is idempotent).
            if (!writeSuccessful() && (!isEnqueued() || writeReleased()))
                releasePayload();
        }
    }

    /**
     * <p>The row for a send that timed out while the connection's forward ACK window never
     * moved - the packet was written and never acknowledged.
     * <p>The connection is a segment, not the middle of the sentence. Its label is 35
     * characters, and with the connection named between the event and the outcome the row
     * reached 105 characters on a live router - past the log page - with the outcome, which
     * is the part an operator acts on, what fell off.
     *
     * @param connection the connection this packet was sent on, as
     *                   {@code Connection.shortLabel()} renders it
     * @return the row, every emitted line inside the log page, never null
     * @since 0.9.72+
     */
    static String ackStarvationRow(String connection) {
        return Log.packRow("No forward ACK progress -> Send failed, the packet was never ACKed",
                           connection);
    }


    /**
     * <p>Pure decision rule for the write-timeout ACK-starvation fail-fast.
     * <p>When a {@code waitForCompletion} reaches its write timeout with this
     * packet still unacknowledged, the send should be treated as failed (rather
     * than silently timing out and dropping the payload) <em>only</em> when the
     * connection made no forward ACK progress at all while we waited. If any
     * other packet was acknowledged during the window, the connection is slow
     * but alive, and this packet's ACK is likely merely coalesced or lost — we
     * must NOT fail it (avoid a false positive that would truncate a legitimate
     * slow-but-progressing transfer).
     * <p>This was extracted as a pure static method so the fail-fast rule is
     * unit-testable without a live {@link Connection} (mirrors the
     * {@code getAdaptiveSynTimeout} evidence-gated pattern).
     *
     * @param packetAcked whether the specific packet was acknowledged
     *                    ({@code WriteStatus.writeSuccessful()})
     * @param highestAckedThrough current connection-wide forward-ACK progress
     *                            ({@code Connection.getHighestAckedThrough()})
     * @param ackProgressAtStart  forward-ACK progress captured at wait start
     * @return {@code true} if this is unambiguously ACK starvation and the send
     *         should fail fast; {@code false} if the connection made progress
     *         (or the packet was acked) and the send should be left to the
     *         normal timeout path
     * @since 0.9.71+
     */
    static boolean isAckStarvation(boolean packetAcked, long highestAckedThrough, long ackProgressAtStart) {
        // If this packet itself made it, there is nothing to fail.
        if (packetAcked) {
            return false;
        }
        // Fail fast only when NO forward ACK progress happened anywhere on the
        // connection since the snapshotted baseline. Strictly greater is the
        // progress signal; equal-or-before means the far end stopped ACKing.
        return highestAckedThrough <= ackProgressAtStart;
    }

    /**
     * <p>Whether this packet was cancelled.
     * @return true if this packet was cancelled
     */
    private synchronized boolean isCancelled() { return _cancelledOn > 0; }

    /**
     * <p>Whether the send was accepted.
     * @return true if this packet was accepted for sending
     */
    public synchronized boolean writeAccepted() { return _acceptedOn > 0 && _cancelledOn <= 0; }

    /**
     * <p>Whether the send failed.
     * @return true if this packet's send failed
     */
    public synchronized boolean writeFailed() { return _cancelledOn > 0; }

    /**
     * <p>Whether the send succeeded and was ACKed.
     * @return true if this packet was successfully sent and ACKed
     */
    public synchronized boolean writeSuccessful() { return _ackOn > 0 && _cancelledOn <= 0; }

    /**
     * <p>Whether this packet's payload has been released and it can no longer be
     * (re)transmitted.
     * <p>Both {@link #ackReceived} and {@link #cancelled} call
     * {@code releasePayload()}, which returns this packet's buffer to the shared
     * outbound payload cache and clears {@code _payload}. Once either has run the
     * packet must never be enqueued again — {@code Packet.writePacket} tolerates
     * a {@code null} payload, so a (re)send would go out as a header-only
     * packet and the data would be lost silently. {@link #isCancelled} alone is
     * insufficient: an ACKed-but-not-cancelled packet also has a released
     * payload.
     * <p>This is the discriminator the retransmit timer uses to skip packets that
     * were acknowledged or cancelled <em>after</em> it snapshotted the outbound
     * set (a use-after-release TOCTOU between {@code Connection.ackPackets} and
     * {@code Connection.RetransmitEvent.timeReached}), mirroring the paced-path
     * guard on {@code getAckTime()}.
     *
     * @return {@code true} if the packet was ACKed or cancelled, so its payload
     * was released; {@code false} if it may still be transmitted
     * @since 0.9.71+
     */
    public synchronized boolean writeReleased() { return _ackOn > 0 || _cancelledOn > 0; }


    /**
     * <p>Generate a pcap/tcpdump-compatible format,
     * so we can use standard debugging tools.
     */
    public void logTCPDump() {
            try {
                I2PSocketManagerFull.pcapWriter.write(this);
            } catch (IOException ioe) {
               if (_log.shouldWarn()) {_log.warn("Pcap write failed -> The packet was not recorded: " + ioe);}
            }
    }

    /**
     * <p>Flag this packet as handed to I2CP for sending.
     *
     * @since 0.9.70+
     */
    public void markEnqueued() { _enqueued = true; }

    /**
     * <p>Report whether this packet has been queued for I2CP send.
     *
     * @return true if this packet has been queued for I2CP send
     * @since 0.9.70+
     */
    public boolean isEnqueued() { return _enqueued; }
}

package net.i2p.router.transport.udp;

import java.net.InetSocketAddress;
import java.util.Queue;
import java.util.concurrent.LinkedBlockingQueue;
import net.i2p.data.DataHelper;
import net.i2p.data.router.RouterIdentity;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;
import net.i2p.util.Addresses;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;

/**
 * <p>Data for a new connection being established, where the remote peer has initiated
 * the connection with us.  In other words, they are Alice and we are Bob.
 */
class InboundEstablishState {  // TODO do all these methods need to be synchronized?
    /** <p>Router context. */
    protected final RouterContext _context;
    /** <p>Logger. */
    protected final Log _log;
    /** <p>Our IP address as seen by Alice. */
    protected byte[] _bobIP;
    /** <p>Our port number as seen by Alice. */
    protected final int _bobPort;
    /** <p>Alice's IP address from the SessionCreated message. */
    protected final byte[] _aliceIP;
    /** <p>Alice's port number. */
    protected final int _alicePort;
    /** <p>Relay tag we sent to Alice. */
    protected long _sentRelayTag;
    /** <p>Identity before signature verification. */
    protected RouterIdentity _receivedUnconfirmedIdentity;
    /** <p>Identity after successful signature verification. */
    protected RouterIdentity _receivedConfirmedIdentity;
    /** <p>Timestamp when establishment began. */
    protected final long _establishBegin;
    /** <p>Last packet send time. */
    protected long _lastSend;
    /** <p>Next scheduled send time. */
    protected long _nextSend;
    /** <p>Remote host identifier for uniqueness. */
    protected final RemoteHostId _remoteHostId;
    /** <p>Current state in the inbound establishment protocol. */
    protected InboundState _currentState;
    /**
     * <p>Whether one caller has already claimed the completion of this attempt,
     * guarded by this object's monitor. Separate from {@link #_currentState}
     * because {@link InboundEstablishState2#getPeerState()} sets that to complete
     * part-way through the completion, so it cannot be the claim.
     */
    private boolean _completionClaimed;
    /** <p>Messages queued while session was being established. */
    private final Queue<OutNetMessage> _queuedMessages;
    /** <p>Count of SessionCreated packets sent (for exponential backoff). */
    protected int _createdSentCount;
    /** <p>Whether Alice asked us to introduce her to someone else. */
    protected boolean _introductionRequested;
    /** <p>Estimated round-trip time. */
    protected int _rtt;

    /**
     * <p>States for inbound SSU session establishment.
     * Tracks the progression of incoming connection setup.
     */
    public enum InboundState {
        /** <p>Nothing known yet. */
        IB_STATE_UNKNOWN,
        /** <p>We have received an initial request. */
        IB_STATE_REQUEST_RECEIVED,
        /** <p>We have sent a signed creation packet. */
        IB_STATE_CREATED_SENT,
        /** <p>We have received one but not all the confirmation packets - never happens in practice - see below. */
        IB_STATE_CONFIRMED_PARTIALLY,
        /** <p>We have all the confirmation packets. */
        IB_STATE_CONFIRMED_COMPLETELY,
        /** <p>We are explicitly failing it. */
        IB_STATE_FAILED,
        /** <p>Successful completion, PeerState created and added to transport. */
        IB_STATE_COMPLETE,

        /**
         * <p>SSU2: We have received a token request.
         * @since 0.9.54
         */
        IB_STATE_TOKEN_REQUEST_RECEIVED,
        /**
         * <p>SSU2: We have received a request but the token is bad.
         * @since 0.9.54
         */
        IB_STATE_REQUEST_BAD_TOKEN_RECEIVED,
        /**
         * <p>SSU2: We have sent a retry.
         * @since 0.9.54
         */
        IB_STATE_RETRY_SENT,
   }

    /**
     * <p>What an inbound establish-state constant means in words.
     * <p>{@code IB_STATE_RETRY_SENT} is a name from the SSU2 handshake state
     * machine; a log line carrying it makes the reader reconstruct which
     * packet we are waiting for. The phrase below states it. The constant stays
     * in the source for grepping, and the phrase is stable across restarts.
     *
     * @param state the state to describe, may be null
     * @return a lower-case clause naming what we were waiting for, never null.
     *         It is a clause, not a sentence: one call site continues its own
     *         sentence with it after "Rejected while", so it stays lower case
     *         here, and a call site that puts it in a {@code State: } segment
     *         raises it with {@link Log#capitalized}.
     * @since 0.9.72+
     */
    static String stateWords(InboundState state) {
        if (state == null) {
            return "unknown";
        }
        switch (state) {
            case IB_STATE_UNKNOWN:                    return "nothing received yet";
            case IB_STATE_REQUEST_RECEIVED:           return "request received, sending the creation packet";
            case IB_STATE_CREATED_SENT:               return "creation sent, waiting for confirmation";
            case IB_STATE_CONFIRMED_PARTIALLY:        return "partly confirmed, waiting for the rest";
            case IB_STATE_CONFIRMED_COMPLETELY:       return "all confirmations received, validating";
            case IB_STATE_FAILED:                     return "already failing the session";
            case IB_STATE_COMPLETE:                   return "session complete";
            case IB_STATE_TOKEN_REQUEST_RECEIVED:     return "token request received, sending the token";
            case IB_STATE_REQUEST_BAD_TOKEN_RECEIVED: return "bad-token request received, sending a retry";
            case IB_STATE_RETRY_SENT:                 return "retry sent, waiting for a new request";
            default:                                  return state.name();
        }
    }

    /**
     * <p>Basic delay before backoff
     * Transmissions at 0, 1, 3, 7 sec.
     * This should be a little shorter than for outbound.
     */
    protected static final long RETRANSMIT_DELAY = SystemVersion.isSlow() ? 1000 : 750;

    /**
     * <p>Max delay including backoff.
     * This should be a little shorter than for outbound.
     * @return the max delay
     */
    protected static long getMaxDelay() { return EstablishmentManager.MAX_IB_ESTABLISH_TIME.get(); }

    /**
     * <p>For SSU2.
     *
     * @param ctx router context, used for the clock and the log
     * @param addr the remote address the session request arrived from, which becomes
     * the peer's address and remote host id
     * @since 0.9.54
     */
    protected InboundEstablishState(RouterContext ctx, InetSocketAddress addr) {
        _context = ctx;
        _log = ctx.logManager().getLog(getClass());
        // A dual-stack socket delivers an IPv4 peer as an IPv4-mapped IPv6 address.
        // Keep the IPv4 bytes: every family test downstream is a length check, and the
        // blocklist and remote-host id are keyed on these bytes, so an unnormalized
        // 16-byte value makes an IPv4 session look like an IPv6 one to all of them.
        _aliceIP = Addresses.normalize(addr.getAddress().getAddress());
        _alicePort = addr.getPort();
        _remoteHostId = new RemoteHostId(_aliceIP, _alicePort);
        _bobPort = 0;
        _currentState = InboundState.IB_STATE_UNKNOWN;
        _establishBegin = ctx.clock().now();
        _queuedMessages = new LinkedBlockingQueue<>();
   }

    /**
     * <p>Current state of the inbound session establishment.
     *
     * @return the current InboundState
     */
    public synchronized InboundState getState() {return _currentState;}

    /**
     * <p>Notify successful completion of the inbound session establishment.
     */
    public synchronized void complete() {_currentState = InboundState.IB_STATE_COMPLETE;}

    /**
     * <p>Claim the completion of this attempt for one caller. The first caller
     * gets true and drives the completion; every other caller gets false and must
     * return without touching the session.
     * <p>Testing the state and then completing it is not enough: the two are each
     * synchronised but the pair is not, and the caller in
     * {@code receiveSessionConfirmed()} holds no monitor at all, so a duplicate
     * SessionConfirmed and the Establisher can both pass the test and both
     * complete the attempt. The second one then adds the peer it just built over
     * itself, and the transport destroys that peer as the predecessor it replaced.
     *
     * @return true if this caller is the one that completes the attempt
     * @since 0.9.72+
     */
    synchronized boolean claimCompletion() {
        _completionClaimed = shouldClaimCompletion(_completionClaimed, _currentState);
        return _completionClaimed;
    }

    /**
     * <p>Whether the completion of an inbound attempt may be claimed by the
     * caller asking, given what has already been claimed and how far the attempt
     * has got.
     *
     * @param claimed true if some caller has already claimed it
     * @param state the state the attempt is in
     * @return true if this is the first claim on an attempt still in flight
     * @since 0.9.72+
     */
    static boolean shouldClaimCompletion(boolean claimed, InboundEstablishState.InboundState state) {
        return !claimed &&
               state != InboundEstablishState.InboundState.IB_STATE_COMPLETE &&
               state != InboundEstablishState.InboundState.IB_STATE_FAILED;
    }

    /**
     * <p>Queue a message to be sent after the session is established.
     * This will only happen if we decide to send something during establishment.
     * @param msg the message to send once the session is established
     * @since 0.9.2
     */
    public void addMessage(OutNetMessage msg) {
        // chance of a duplicate here in a race, that's ok
        if (!_queuedMessages.contains(msg)) {_queuedMessages.offer(msg);}
        else if (_log.shouldDebug())
            _log.debug("Attempt to add duplicate message to queue -> Already queued" +
                       " * MsgID: " + msg.getMessageId());
   }

    /**
     * <p>Pull from the message queue.
     * @return null if none
     * @since 0.9.2
     */
    public OutNetMessage getNextQueuedMessage() {return _queuedMessages.poll();}

    /**
     * <p>Alice's apparent IP address.
     *
     * @return the IP address Alice appears to be connecting from
     */
    public byte[] getSentIP() {return _aliceIP;}

    /**
     * <p>Alice's apparent port number.
     *
     * @return the port Alice appears to be connecting from
     */
    public int getSentPort() {return _alicePort;}

    /**
     * <p>Mark this establishment attempt as failed.
     */
    public synchronized void fail() {_currentState = InboundState.IB_STATE_FAILED;}

    /**
     * <p>The relay tag we sent to Alice in the SessionCreated message.
     *
     * @return the relay tag, or 0 if not yet sent
     */
    public synchronized long getSentRelayTag() {return _sentRelayTag;}

    /**
     * <p>Set the relay tag to include in the SessionCreated message.
     *
     * @param tag the relay tag
     */
    public synchronized void setSentRelayTag(long tag) {_sentRelayTag = tag;}

    /**
     * <p>Record that a SessionCreated packet was just sent, update backoff state.
     */
    public synchronized void createdPacketSent() {
        _lastSend = _context.clock().now();
        long delay;
        if (_createdSentCount == 0) {delay = RETRANSMIT_DELAY;}
        else {delay = Math.min(RETRANSMIT_DELAY << _createdSentCount, getMaxDelay());}
        _createdSentCount++;
        _nextSend = _lastSend + delay;
        if ((_currentState == InboundState.IB_STATE_UNKNOWN) ||
            (_currentState == InboundState.IB_STATE_REQUEST_RECEIVED)) {
            _currentState = InboundState.IB_STATE_CREATED_SENT;
       }
   }

    /**
     * <p>How long have we been trying to establish this session?
     *
     * @return the elapsed time in milliseconds
     */
    public long getLifetime() {return getLifetime(_context.clock().now());}

    /**
     * <p>How long have we been trying to establish this session, using the given time.
     *
     * @param now the reference time
     * @return the elapsed time in milliseconds
     * @since 0.9.57
     */
    public long getLifetime(long now) {return now - _establishBegin;}

    /**
     * <p>The next time at which we should send a packet for this establishment.
     * Returns the receive time after receiving a packet (including after constructor),
     * or the send time plus backoff delay after sending a packet.
     *
     * @return the next scheduled send time
     */
    public synchronized long getNextSendTime() {return _nextSend;}

    /**
     * <p>The estimated round-trip time for this establishment.
     *
     * @return the RTT in milliseconds
     */
    synchronized int getRTT() {return _rtt;}

    /**
     * <p>The RemoteHostId that uniquely identifies this establishment attempt.
     *
     * @return the remote host identifier
     */
    RemoteHostId getRemoteHostId() {return _remoteHostId;}

    /**
     * <p>The confirmed identity of Alice (null if forged/unknown).
     * Note that this isn't really confirmed - see below.
     *
     * @return Alice's RouterIdentity, or null
     */
    public synchronized RouterIdentity getConfirmedIdentity() {
        return _receivedConfirmedIdentity;
    }

    /**
     * <p>Update the next send time to now, as we just received a packet.
     * Must call from synchronized method only.
     */
    protected void packetReceived() {_nextSend = _context.clock().now();}

    /**
     * <p>Return a human-readable description of this establish state.
     *
     * @return debug string with peer address, lifetime, relay tag, and state
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(128);
        buf.append("InboundEstablishState ");
        buf.append(Addresses.toString(_aliceIP, _alicePort));
        buf.append("\n* Lifetime: ").append(DataHelper.formatDuration(getLifetime()));
        if (_sentRelayTag > 0) {buf.append(" * RelayTag: ").append(_sentRelayTag);}
        buf.append(" * State: ").append(Log.capitalized(stateWords(_currentState)));
        return buf.toString();
   }

}

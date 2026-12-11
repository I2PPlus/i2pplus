package net.i2p.router.transport.udp;

import java.util.Queue;
import java.util.concurrent.LinkedBlockingQueue;
import net.i2p.data.DataHelper;
import net.i2p.data.SessionKey;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterIdentity;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;

/**
 * <p>Data for a new connection being established, where we initiated the
 * connection with a remote peer.  In other words, we are Alice and
 * they are Bob.
 */
class OutboundEstablishState {
    /** <p>The router context. */
    protected final RouterContext _context;
    /** <p>Logger. */
    protected final Log _log;
    /** <p>Bob's IP, from the SessionRequest message. */
    protected byte[] _bobIP;
    /** <p>Bob's port. */
    protected int _bobPort;
    /** <p>Alice's IP, from the SessionCreated message. */
    protected byte[] _aliceIP;
    /** <p>Alice's port. */
    protected int _alicePort;
    /** <p>Received relay tag. */
    protected long _receivedRelayTag;
    /** <p>Received signed on time. */
    private long _receivedSignedOnTime;
    /** <p>Sent signed on time, from the SessionConfirmed message. */
    private long _sentSignedOnTime;
    /** <p>Establish begin time. */
    protected final long _establishBegin;
    /** <p>Last send time. */
    protected long _lastSend;
    /** <p>Next send time. */
    protected long _nextSend;
    /** <p>Remote host ID. */
    protected RemoteHostId _remoteHostId;
    /** <p>Claimed address. */
    private final RemoteHostId _claimedAddress;
    /** <p>Remote peer. */
    protected final RouterIdentity _remotePeer;
    /** <p>Whether extended options are allowed. */
    private final boolean _allowExtendedOptions;
    /** <p>Whether introduction is needed. */
    private final boolean _needIntroduction;
    /** <p>Introduction key. */
    private final SessionKey _introKey;
    /** <p>Queued messages. */
    private final Queue<OutNetMessage> _queuedMessages;
    /** <p>Current state. */
    protected OutboundState _currentState;
    /** <p>Introduction nonce. */
    private long _introductionNonce;
    /** <p>Whether first message is our DSM. */
    private boolean _isFirstMessageOurDSM;
    /** <p>Remote address. */
    private final UDPAddress _remoteAddress;
    /** <p>Whether establishment complete. */
    private boolean _complete;
    /** <p>Confirmed sent count. */
    private int _confirmedSentCount;
    /** <p>Request sent count. */
    protected int _requestSentCount;
    /** <p>Intro sent count. */
    private int _introSentCount;
    /** <p>Confirmed sent time. */
    private long _confirmedSentTime;
    /** <p>Request sent time. */
    protected long _requestSentTime;
    /** <p>Intro sent time. */
    private long _introSentTime;
    /** <p>Round trip time. */
    protected int _rtt;

    /**
     * <p>States for outbound SSU session establishment.
     * Tracks the progression of outgoing connection setup.
     */
    public enum OutboundState {
        /** <p>Nothing sent yet. */
        OB_STATE_UNKNOWN,
        /** <p>We have sent an initial request. */
        OB_STATE_REQUEST_SENT,
        /** <p>We have received a signed creation packet. */
        OB_STATE_CREATED_RECEIVED,
        /** <p>We have sent one or more confirmation packets. */
        OB_STATE_CONFIRMED_PARTIALLY,
        /** <p>We have received a data packet. */
        OB_STATE_CONFIRMED_COMPLETELY,
        /** <p>We need to have someone introduce us to the peer, but haven't received a RelayResponse yet. */
        OB_STATE_PENDING_INTRO,
        /** <p>RelayResponse received. */
        OB_STATE_INTRODUCED,
        /** <p>SessionConfirmed failed validation. */
        OB_STATE_VALIDATION_FAILED,

        /**
         * <p>SSU2: We don't have a token.
         * @since 0.9.54
         */
        OB_STATE_NEEDS_TOKEN,
        /**
         * <p>SSU2: We have sent a token request.
         * @since 0.9.54
         */
        OB_STATE_TOKEN_REQUEST_SENT,
        /**
         * <p>SSU2: We have received a retry.
         * @since 0.9.54
         */
        OB_STATE_RETRY_RECEIVED,
        /**
         * <p>SSU2: We have sent a session request after receiving a retry.
         * @since 0.9.54
         */
        OB_STATE_REQUEST_SENT_NEW_TOKEN
    }

    /**
     * <p>What an outbound establish-state constant means in words.
     * <p>A log line that prints {@code OB_STATE_TOKEN_REQUEST_SENT} asks the
     * reader at 3am to know the SSU2 handshake state machine; the phrase below
     * says what the router was waiting for, which is the part they need. The
     * constant is still greppable in the source, and the phrase is stable so a
     * line can be matched across restarts.
     *
     * @param state the state to describe, may be null
     * @return a lower-case clause naming what we were waiting for, never null.
     *         It is a value, not a sentence: a call site puts it after a
     *         {@code State: } label or continues its own sentence with it, and
     *         capitalizes only if it stands immediately after an arrow.
     * @since 0.9.72+
     */
    static String stateWords(OutboundState state) {
        if (state == null) {
            return "unknown";
        }
        switch (state) {
            case OB_STATE_UNKNOWN:                  return "nothing sent yet";
            case OB_STATE_REQUEST_SENT:             return "request sent, waiting for reply";
            case OB_STATE_CREATED_RECEIVED:         return "creation received, sending confirmation";
            case OB_STATE_CONFIRMED_PARTIALLY:      return "confirmation sent, waiting for data";
            case OB_STATE_CONFIRMED_COMPLETELY:     return "data received, session established";
            case OB_STATE_PENDING_INTRO:            return "waiting for an introducer";
            case OB_STATE_INTRODUCED:               return "relay received, sending request";
            case OB_STATE_VALIDATION_FAILED:        return "confirmation failed validation";
            case OB_STATE_NEEDS_TOKEN:              return "waiting for a token";
            case OB_STATE_TOKEN_REQUEST_SENT:       return "token request sent";
            case OB_STATE_RETRY_RECEIVED:           return "retry received, sending request";
            case OB_STATE_REQUEST_SENT_NEW_TOKEN:   return "request sent with new token";
            default:                                return state.name();
        }
    }

    /**
     * <p>Flat delay between all retransmits (no exponential backoff).
     * Handshake packets are tiny (~200B) and infrequent per-peer,
     * so the bandwidth cost of flat retransmission is negligible.
     * The OB_MESSAGE_TIMEOUT (2.5s) bounds total retransmits per establishment phase.
     * <p>
     * Was 1000ms with exponential doubling (max gap 16s).
     * Reduced to 500ms, now 200ms for sub-100ms message delivery.
     */
    protected static final long RETRANSMIT_DELAY = SystemVersion.isSlow() ? 300 : 200;

    /** <p>Max delay including backoff (15 seconds). */
    protected static final long MAX_DELAY = 15*1000L;

    /**
     * <p>Milliseconds before a peer is contacted again so the firewall
     * hole opens
     */
    private static final long WAIT_FOR_HOLE_PUNCH_DELAY = 500;

    /**
     * <p>For SSU2.
     *
     * @param ctx the router context
     * @param claimedAddress the claimed address from the netdb
     * @param remoteHostId the remote host ID
     * @param remotePeer the remote peer identity
     * @param needIntroduction whether introduction is needed
     * @param introKey the introduction key
     * @param addr the UDP address
     * @since 0.9.54
     */
    protected OutboundEstablishState(RouterContext ctx, RemoteHostId claimedAddress,
                                   RemoteHostId remoteHostId,
                                   RouterIdentity remotePeer,
                                   boolean needIntroduction,
                                   SessionKey introKey, UDPAddress addr) {
        _context = ctx;
        _log = ctx.logManager().getLog(getClass());
        if (claimedAddress != null) {
            _bobIP = claimedAddress.getIP();
            _bobPort = claimedAddress.getPort();
        } else {
            //_bobIP = null;
            _bobPort = -1;
        }
        _claimedAddress = claimedAddress;
        _remoteHostId = remoteHostId;
        _allowExtendedOptions = false;
        _needIntroduction = needIntroduction;
        _remotePeer = remotePeer;
        _introKey = introKey;
        _queuedMessages = new LinkedBlockingQueue<>();
        _establishBegin = ctx.clock().now();
        _remoteAddress = addr;
        _introductionNonce = -1;
        if (addr.getIntroducerCount() > 0) {
            if (_log.shouldDebug())
                _log.debug("New outbound establish to " + remotePeer.calculateHash() +
                           ", with address: " + addr);
            _currentState = OutboundState.OB_STATE_PENDING_INTRO;
        } else {
            _currentState = OutboundState.OB_STATE_UNKNOWN;
        }
    }

    /**
     * <p>Version of the SSU protocol in use.
     *
     * @return the protocol version
     * @since 0.9.54
     */
    public int getVersion() { return 1; }

    /**
     * <p>Current outbound handshake state.
     *
     * @return the current outbound state
     */
    public synchronized OutboundState getState() { return _currentState; }

    /**
     * <p>Mark as complete.
     *
     * @return whether it was previously complete
     */
    public synchronized boolean complete() {
        boolean already = _complete;
        _complete = true;
        return already;
    }

    /**
     * <p>Remote address of the peer.
     *
     * @return the remote address
     */
    public UDPAddress getRemoteAddress() { return _remoteAddress; }

    /**
     * <p>Introduction nonce.
     *
     * @param nonce the introduction nonce
     */
    public void setIntroNonce(long nonce) { _introductionNonce = nonce; }

    /**
     * <p>Introduction nonce, or -1 if unset.
     *
     * @return the nonce, or -1
     */
    public long getIntroNonce() { return _introductionNonce; }

    /**
     * <p>Are we allowed to send extended options to this peer?
     *
     * @return true if allowed
     * @since 0.9.24
     */
    public boolean isExtendedOptionsAllowed() { return _allowExtendedOptions; }

    /**
     * <p>Should we ask this peer to be an introducer for us?
     * Ignored unless allowExtendedOptions is true.
     *
     * @return true if introduction is needed
     * @since 0.9.24
     */
    public boolean needIntroduction() { return _needIntroduction; }

    /**
     * <p>Round-trip time estimate.
     *
     * @return round-trip time in milliseconds, measured during the handshake
     */
    synchronized int getRTT() { return _rtt; }

    /**
     * <p>Queue a message to be sent after the session is established.
     *
     * @param msg the message to queue
     */
    public void addMessage(OutNetMessage msg) {
        if (_queuedMessages.isEmpty()) {
            I2NPMessage m = msg.getMessage();
            if (m.getType() == DatabaseStoreMessage.MESSAGE_TYPE) {
               DatabaseStoreMessage dsm = (DatabaseStoreMessage) m;
               if (dsm.getKey().equals(_context.routerHash())) {
                   // version 2 sends our RI in handshake
                   if (getVersion() > 1)
                       return;
                   _isFirstMessageOurDSM = true;
               }
           }
        }
        // chance of a duplicate here in a race, that's ok
        if (!_queuedMessages.contains(msg))
            _queuedMessages.offer(msg);
        else if (_log.shouldDebug())
             _log.debug("Attempt to add duplicate message to queue -> Already queued (MsgID " + msg.getMessageId() + ')');
    }

    /**
     * <p>Is the first message queued our own DatabaseStoreMessage?
     *
     * @return true if the first queued message is our DSM
     * @since 0.9.12
     */
    public boolean isFirstMessageOurDSM() {
        return _isFirstMessageOurDSM;
    }

    /**
     * <p>Next queued message.
     *
     * @return the next queued message, or null if none
     */
    public OutNetMessage getNextQueuedMessage() {
        return _queuedMessages.poll();
    }

    /**
     * <p>Remote router identity.
     *
     * @return the remote identity
     */
    public RouterIdentity getRemoteIdentity() { return _remotePeer; }

    /**
     * <p>Bob's introduction key, as published in the netdb.
     *
     * @return the intro key
     */
    public SessionKey getIntroKey() { return _introKey; }

    /**
     * <p>The remote side (Bob) - note that in some places he's called Charlie.
     * Warning - may change after introduction. May be null before introduction.
     *
     * @return the sent IP, or null
     */
    public synchronized byte[] getSentIP() { return _bobIP; }

    /**
     * <p>The remote side (Bob) - note that in some places he's called Charlie.
     * Warning - may change after introduction. May be -1 before introduction.
     *
     * @return the sent port, or -1
     */
    public synchronized int getSentPort() { return _bobPort; }

    /**
     * <p>Blocking call (run in the establisher thread) to determine if the
     * session was created properly.  If it wasn't, all the SessionCreated
     * remnants are dropped (perhaps they were spoofed, etc) so that we can
     * receive another one
     * <p>
     * Generates session key and mac key.
     *
     * @return true if valid
     */
    public synchronized boolean validateSessionCreated() {
        throw new UnsupportedOperationException("see override");
    }

    /**
     * <p>The SessionCreated validation failed.
     */
    public synchronized void fail() {
        _aliceIP = null;
        _receivedRelayTag = 0;
        _receivedSignedOnTime = -1;
        // sure, there's a chance the packet was corrupted, but in practice
        // this means that Bob doesn't know his external port, so give up.
        _currentState = OutboundState.OB_STATE_VALIDATION_FAILED;

        _nextSend = _context.clock().now();
    }

    /**
     * <p>Relay tag received from the introducer.
     *
     * @return the received relay tag
     */
    public synchronized long getReceivedRelayTag() { return _receivedRelayTag; }
    /**
     * <p>Time the signed-on packet was sent.
     *
     * @return the sent signed-on time
     */
    public synchronized long getSentSignedOnTime() { return _sentSignedOnTime; }
    /**
     * <p>Time the signed-on packet was received.
     *
     * @return the received signed-on time
     */
    public synchronized long getReceivedSignedOnTime() { return _receivedSignedOnTime; }
    /**
     * <p>IP address reported by the peer.
     *
     * @return the received IP
     */
    public synchronized byte[] getReceivedIP() { return _aliceIP; }
    /**
     * <p>Port reported by the peer.
     *
     * @return the received port
     */
    public synchronized int getReceivedPort() { return _alicePort; }

    /** <p>Note that we just sent the SessionConfirmed packet. */
    public synchronized void confirmedPacketsSent() {
        _lastSend = _context.clock().now();
        long delay;
        if (_confirmedSentCount == 0) {
            delay = RETRANSMIT_DELAY;
            _confirmedSentTime = _lastSend;
        } else {
            delay = Math.min(RETRANSMIT_DELAY,
                             _confirmedSentTime + EstablishmentManager.OB_MESSAGE_TIMEOUT - _lastSend);
        }
        _confirmedSentCount++;
        _nextSend = _lastSend + delay;
        if (_log.shouldDebug())
            _log.debug("Scheduling confirm packets -> Next send in " +
                       DataHelper.formatDuration(delay) + "\n* " + this);
        if (_currentState == OutboundState.OB_STATE_UNKNOWN ||
            _currentState == OutboundState.OB_STATE_PENDING_INTRO ||
            _currentState == OutboundState.OB_STATE_INTRODUCED ||
            _currentState == OutboundState.OB_STATE_REQUEST_SENT ||
            _currentState == OutboundState.OB_STATE_CREATED_RECEIVED)
            _currentState = OutboundState.OB_STATE_CONFIRMED_PARTIALLY;
    }

    /**
     * <p>When we sent the first SessionConfirmed packet.
     *
     * @return the time, or 0 if not yet sent
     * @since 0.9.2
     */
    public long getConfirmedSentTime() { return _confirmedSentTime; }

    /** <p>Note that we just sent the SessionRequest packet. */
    public synchronized void requestSent() {
        _lastSend = _context.clock().now();
        long delay;
        if (_requestSentCount == 0) {
            delay = RETRANSMIT_DELAY;
            _requestSentTime = _lastSend;
        } else {
            delay = Math.min(RETRANSMIT_DELAY,
                             _requestSentTime + EstablishmentManager.OB_MESSAGE_TIMEOUT - _lastSend);
        }
        _requestSentCount++;
        _nextSend = _lastSend + delay;
        if (_log.shouldDebug())
            _log.debug("Sent a Session Request packet -> Next send in " + DataHelper.formatDuration(delay) +
                       " * State: " + this);
        if (_currentState == OutboundState.OB_STATE_UNKNOWN ||
            _currentState == OutboundState.OB_STATE_INTRODUCED)
            _currentState = OutboundState.OB_STATE_REQUEST_SENT;
    }


    /**
     * <p>When we sent the first SessionRequest packet.
     *
     * @return the time, or 0 if not yet sent
     * @since 0.9.2
     */
    public long getRequestSentTime() { return _requestSentTime; }

    /** <p>Note that we just sent the RelayRequest packet. */
    public synchronized void introSent() {
        _lastSend = _context.clock().now();
        long delay;
        if (_introSentCount == 0) {
            delay = RETRANSMIT_DELAY;
            _introSentTime = _lastSend;
        } else {
            delay = Math.min(RETRANSMIT_DELAY,
                             _introSentTime + EstablishmentManager.OB_MESSAGE_TIMEOUT - _lastSend);
        }
        _introSentCount++;
        _nextSend = _lastSend + delay;
        if (_currentState == OutboundState.OB_STATE_UNKNOWN)
            _currentState = OutboundState.OB_STATE_PENDING_INTRO;
    }

    /**
     * <p>When we sent the first RelayRequest packet.
     *
     * @return the time, or 0 if not yet sent
     * @since 0.9.2
     */
    public long getIntroSentTime() { return _introSentTime; }

    /**
     * <p>Note that the introduction is still being set up - a RouterInfo lookup we
     * have sent for an introducer, or a connection to one that has not landed
     * yet - and schedule the next pass without starting the introduction
     * deadline or counting another relay request.
     * <p>
     * Only a RelayRequest has a deadline to miss. Treating the first lookup as if
     * it were one gave a lookup with a 10-second timeout a 2.5-second window, so
     * the attempt at any peer whose introducer RIs we do not already hold ended
     * before the lookup could answer, and it was retried from scratch.
     *
     * @since 0.9.72+
     */
    public synchronized void introductionPending() {
        long now = _context.clock().now();
        long delay = RETRANSMIT_DELAY;
        if (_introSentCount > 0)
            delay = Math.min(delay, _introSentTime + EstablishmentManager.OB_MESSAGE_TIMEOUT - now);
        _nextSend = now + delay;
        if (_currentState == OutboundState.OB_STATE_UNKNOWN)
            _currentState = OutboundState.OB_STATE_PENDING_INTRO;
    }

    /**
     * <p>Record that the introduction failed.
     */
    public synchronized void introductionFailed() {
        _nextSend = _context.clock().now();
        // keep the state as OB_STATE_PENDING_INTRO, so next time the EstablishmentManager asks us
        // whats up, it'll try a new random intro peer
    }

    /**
     * <p>This changes the remoteHostId from a hash-based one or possibly
     * incorrect IP/port to what the introducer told us.
     * All params are for the remote end (NOT the introducer) and must have been validated already.
     *
     * @param bobIP the remote IP
     * @param bobPort the remote port
     */
    public synchronized void introduced(byte[] bobIP, int bobPort) {
        if (_currentState != OutboundState.OB_STATE_PENDING_INTRO)
            return; // we've already successfully been introduced, so don't overwrite old settings
        _nextSend = _context.clock().now() + WAIT_FOR_HOLE_PUNCH_DELAY; // wait briefly for the hole punching
        _currentState = OutboundState.OB_STATE_INTRODUCED;
        if (_claimedAddress != null && bobPort == _bobPort && DataHelper.eq(bobIP, _bobIP)) {
            // he's who he said he was
            _remoteHostId = _claimedAddress;
        } else {
            // no IP/port or wrong IP/port in RI
            _bobIP = bobIP;
            _bobPort = bobPort;
            _remoteHostId = new RemoteHostId(bobIP, bobPort);
        }
        if (_log.shouldInfo())
            _log.info("Introduced to " + _remoteHostId + ", attempting to establish connection");
    }

    /**
     * <p>Accelerate response to RelayResponse if we haven't sent it yet.
     *
     * @return true if we should send the SessionRequest now
     * @since 0.9.15
     */
    synchronized boolean receiveHolePunch() {
        if (_currentState != OutboundState.OB_STATE_INTRODUCED)
            return false;
        if (_requestSentCount > 0)
            return false;
        long now = _context.clock().now();
        if (_log.shouldInfo())
            _log.info("Accelerating Session Request by " + (_nextSend - now) + "ms " + toString());
        _nextSend = now;
        return true;
    }

    /**
     * <p>How long have we been trying to establish this session?
     *
     * @return the lifetime in milliseconds
     */
    public long getLifetime() { return getLifetime(_context.clock().now()); }

    /**
     * <p>How long have we been trying to establish this session?
     *
     * @param now the current time
     * @return the lifetime in milliseconds
     * @since 0.9.57
     */
    public long getLifetime(long now) { return now - _establishBegin; }

    /**
     * <p>Time the establish began.
     *
     * @return the establish begin time
     */
    public long getEstablishBeginTime() { return _establishBegin; }

    /**
     * <p>The next time a message should be sent.
     *
     * @return 0 at initialization (to force sending session request),
     *         rcv time after receiving a packet,
     *         send time + delay after sending a packet (including session request)
     */
    public synchronized long getNextSendTime() { return _nextSend; }

    /**
     * <p>Whether the state machine has already scheduled a resend.
     * <p>Derived rather than counted: the first send stamps {@code _lastSend} with the
     * same clock reading as {@code _establishBegin}, so a strictly later stamp means a
     * subsequent send. This is what lets the establishment deadline be extended only
     * once retransmission has genuinely failed, instead of holding every attempt - the
     * overwhelming majority of which are a peer that is simply not there - to the longer
     * budget.
     *
     * @return true if anything has been sent since the state was created
     * @since 0.9.71+
     */
    public synchronized boolean hasRetried() { return _lastSend > _establishBegin; }

    /**
     * <p>This should be what the state is currently indexed by in the _outboundStates table.
     * Beware -
     * During introduction, this is a router hash.
     * After {@link #introduced} is called, this is set to the IP/port the introducer told us.
     * @return non-null
     */
    RemoteHostId getRemoteHostId() { return _remoteHostId; }

    /**
     * <p>This will never be a hash-based address.
     * This is the 'claimed' (unverified) address from the netdb, or null.
     * It is not changed after introduction. Use getRemoteHostId() for the verified address.
     * @return may be null
     */
    RemoteHostId getClaimedAddress() { return _claimedAddress; }

    /** <p>We have received a real data packet, so we're done establishing. */
    public synchronized void dataReceived() {
        packetReceived();
        _currentState = OutboundState.OB_STATE_CONFIRMED_COMPLETELY;
    }

    /**
     * <p>Call from synchronized method only.
     */
    protected void packetReceived() {
        _nextSend = _context.clock().now();
    }

    /** <p>String representation. */
    @Override
    public String toString() {
        return "OutboundEstablishState [" + _remotePeer.getHash().toShortBase64() + "] " + _remoteHostId +
               "\n* Lifetime: " + DataHelper.formatDuration(getLifetime()) + ' ' + _currentState;
    }
}

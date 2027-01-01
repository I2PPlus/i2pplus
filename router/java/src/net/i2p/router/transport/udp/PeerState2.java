package net.i2p.router.transport.udp;

import static net.i2p.router.transport.udp.SSU2Util.*;

import com.southernstorm.noise.protocol.CipherState;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import net.i2p.data.ByteArray;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.I2NPMessageException;
import net.i2p.data.i2np.I2NPMessageImpl;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.RouterContext;
import net.i2p.router.networkdb.kademlia.FloodfillNetworkDatabaseFacade;
import net.i2p.router.networkdb.kademlia.KademliaNetworkDatabaseFacade;
import net.i2p.router.transport.TransportUtil;
import net.i2p.router.transport.udp.PacketBuilder2.Fragment;
import net.i2p.util.Addresses;
import net.i2p.util.HexDump;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Contain all of the state about a UDP connection to a peer.
 * This is instantiated only after a connection is fully established.
 * <p>
 * Public only for UI peers page. Not a public API, not for external use.
 * <p>
 * SSU2 only.
 *
 * @since 0.9.54
 */
public class PeerState2 extends PeerState implements SSU2Payload.PayloadCallback, SSU2Bitfield.Callback, SSU2Sender {
    /** <p>Connection id we send with. */
    private final long _sendConnID;
    /** <p>Connection id we receive with. */
    private final long _rcvConnID;
    /** <p>Next SSU2 packet number to send. */
    private final AtomicLong _packetNumber = new AtomicLong();
    /** <p>Last usable outbound packet number, see getNextPacketNumber(). @since 0.9.71+ */
    private static final long MAX_PACKET_NUMBER = 0xFFFFFF00L;
    /** <p>Key of the last ACK block received, to skip a duplicate. */
    private final AtomicLong _lastAckKey = new AtomicLong(-1);
    /** <p>ChaCha20 state for encrypting sent packets. */
    private final CipherState _sendCha;
    /** <p>ChaCha20 state for decrypting received packets. */
    private final CipherState _rcvCha;
    /** <p>First header encryption key for sending. */
    private final byte[] _sendHeaderEncryptKey1;
    /** <p>First header encryption key for receiving. */
    private final byte[] _rcvHeaderEncryptKey1;
    /** <p>Second header encryption key for sending. */
    private final byte[] _sendHeaderEncryptKey2;
    /** <p>Second header encryption key for receiving. */
    private final byte[] _rcvHeaderEncryptKey2;
    /** <p>Bitfield of received message numbers. */
    private final SSU2Bitfield _receivedMessages;
    /**
     * <p>PS1 has _ackedMessages which is a map of message ID to sequence number.
     * Here we have the reverse, a bitfield of acked packet (sequence) numbers,
     * and map of unacked packet (sequence) numbers to the fragments that packet contained.
     */
    private final SSU2Bitfield _ackedMessages;
    /** <p>Sent messages awaiting acks, by message id. */
    private final ConcurrentHashMap<Long, List<PacketBuilder2.Fragment>> _sentMessages;
    /** <p>Timer scheduling acks and retransmits. */
    private final ACKTimer _ackTimer;

    /**
     * <p>When sent messages were last expired. Volatile: the PacketPusher thread
     * and the transport's maintenance timer both read and write it, and the pair
     * decides which of them sweeps.
     */
    private volatile long _sentMessagesLastExpired;
    /** <p>Our IP as the peer sees it. */
    private volatile byte[] _ourIP;
    /** <p>Our port as the peer sees it. */
    private volatile int _ourPort;
    /** <p>Reason code for destroying this state. */
    private volatile int _destroyReason;

    /** <p>Session Confirmed packets held for retransmission. */
    private byte[][] _sessConfForReTX;
    /** <p>When a Session Confirmed was last sent. */
    private long _sessConfSentTime;
    /** <p>Session Confirmed retransmit attempts so far. */
    private int _sessConfSentCount;

    /**
     * <p>State of one SSU2 connection migration.
     */
    private enum MigrationState {
        /** <p>No migration in progress. */
        MIGRATION_STATE_NONE,
        /** <p>A migration was chosen and is being attempted. */
        MIGRATION_STATE_PENDING
    }

    /**
     * <p>Decision of the connection-migration classifier for MIGRATION_STATE_PENDING.
     *
     * @since 0.9.71+
     */
    enum MigrationPendingDecision {
        /** <p>Packet from the current (pre-migration) remote host, cancel the migration. */
        CANCEL,
        /** <p>Migration timed out and must be reset to NONE. */
        EXPIRED,
        /** <p>From the pending host and the retransmit interval has elapsed. */
        RETRANSMIT,
        /** <p>From the pending host but within the retransmit interval, keep waiting. */
        STILL_WAITING,
        /** <p>a third address entirely, do not switch. */
        THIRD_ADDRESS
    }
    /** <p>Lock for the connection migration state. */
    private final Object _migrationLock = new Object();
    /** <p>Current connection migration state. */
    private MigrationState _migrationState = MigrationState.MIGRATION_STATE_NONE;
    /** <p>When the current migration started. */
    private long _migrationStarted;
    /** <p>When the next migration path challenge is due. */
    private long _migrationNextSendTime;
    /** <p>Data of the path challenge we sent. */
    private byte[] _pathChallengeData;
    /**
     * <p>Data of the path challenge the attempt before this one sent, kept only
     * while the migration is still aimed at the same host id. A peer with two
     * sockets answers the challenge we replaced on the way to its reply arriving,
     * and that reply is the path proof we asked for - dropping it re-armed a
     * migration that could never complete.
     */
    private byte[] _prevPathChallengeData;
    /** <p>Path challenges sent for the current migration. */
    private long _pathChallengeSendCount;
    /** <p>New host id pending confirmation during migration. */
    private RemoteHostId _pendingRemoteHostId;
    /** <p>Path challenge retransmissions before the migration is declared expired. */
    static final int MAX_PATH_CHALLENGE_SENDS = 4;
    /** <p>Total time a path challenge may span, in ms, before it is declared expired. */
    static final long MAX_PATH_CHALLENGE_TIME = 30*1000L;
    /** <p>Base interval between path challenge sends in ms, doubled per retransmission. */
    static final long PATH_CHALLENGE_DELAY = 5*1000L;

    /**
     * <p>Stat name for a path response from the host we challenged that did not
     * echo that challenge.
     * <p>A constant, like the two below it, so the write here and the registration
     * in the transport cannot drift apart. {@code addRateData()} drops the sample
     * for a name nobody created, so a write with no registration reports nothing
     * while looking like a working counter - all three were in that state.
     *
     * @since 0.9.72+
     */
    static final String STAT_PATH_RESPONSE_MISMATCH = "udp.pathResponseMismatch";
    /**
     * <p>Stat name for how long a complete multi-fragment message took to arrive, in ms.
     *
     * @since 0.9.72+
     */
    static final String STAT_RECEIVED_COMPLETE_TIME = "udp.receivedCompleteTime";
    /**
     * <p>Stat name for how many fragments went into a fully received message.
     *
     * @since 0.9.72+
     */
    static final String STAT_RECEIVED_COMPLETE_FRAGMENTS = "udp.receivedCompleteFragments";

    /**
     * <p>Smallest MTU we will advertise to SSU2 peers, in bytes.
     */
    public static final int MIN_MTU = 1280;
    /**
     * <p>Largest MTU we will advertise to SSU2 peers, in bytes.
     */
    public static final int MAX_MTU = 1500;
    /**
     * <p>MTU advertised unless the profile overrides it.
     */
    public static final int DEFAULT_MTU = MAX_MTU;
    /**
     * <p>MIN_MLKEM768_IPV4_MTU.
     */
    public static final int MIN_MLKEM768_IPV4_MTU = 1318;
    /**
     * <p>MIN_MLKEM768_IPV6_MTU.
     */
    public static final int MIN_MLKEM768_IPV6_MTU = 1338;

    /** <p>Message numbers tracked in the received bitfield. */
    /** <p>Packets the send and receive ACK windows cover. */
    static final int BITFIELD_SIZE = 512;
    /** <p>Session Confirmed retransmits before giving up. */
    private static final int MAX_SESS_CONF_RETX = 5;
    /** <p>Configurable sent-messages sweep interval. Default 60s, shortened under load. */
    private static volatile long _sentMessagesCleanTime = 60*1000L;
    /**
     * <p>Whether debug logging is on for this peer.
     *
     * @return true if debug logging is enabled
     */
    private boolean shouldLogDebug() { return _log.shouldDebug(); }

    /**
     * <p>Current sent-messages cleanup interval.
     *
     * @return current sent-messages cleanup interval in ms
     * @since 0.9.70+
     */
    public static long getSentMessagesCleanTime() { return _sentMessagesCleanTime; }

    /**
     * <p>Sent-messages cleanup interval, called by Tuner.
     * @param ms cleanup interval in ms, clamped to [2000, 300000]
     * @since 0.9.70+
     */
    public static void setSentMessagesCleanTime(long ms) {
        _sentMessagesCleanTime = Math.max(2000L, Math.min(300000L, ms));
    }

    /**
     * <p>A session with a remote peer over SSU2: the connection ids, the four
     * cipher states and the header encryption keys are all fixed here, so the
     * transport can build one without a separate handshake step.
     * <p>If inbound, caller MUST immediately call setWeRelayToThemAs() (if nonzero) and sendAck0().
     *
     * @param ctx the router context
     * @param transport the UDP transport this session runs on
     * @param remoteAddress the peer's address, which may change on migration
     * @param remotePeer the peer's router hash
     * @param isInbound true if the peer opened the session, false if we did
     * @param rtt from the EstablishState, or 0 if not available
     * @param sendCha the outbound cipher state for payload blocks
     * @param rcvCha the inbound cipher state for payload blocks
     * @param sendID the connection id we send in every block header
     * @param rcvID the connection id the peer sends in every block header
     * @param sendHdrKey1 the first outbound header encryption key
     * @param sendHdrKey2 the second outbound header encryption key
     * @param rcvHdrKey2 the second inbound header encryption key
     */
    public PeerState2(RouterContext ctx, UDPTransport transport,
                     InetSocketAddress remoteAddress, Hash remotePeer, boolean isInbound, int rtt,
                     CipherState sendCha, CipherState rcvCha, long sendID, long rcvID,
                     byte[] sendHdrKey1, byte[] sendHdrKey2, byte[] rcvHdrKey2) {
        super(ctx, transport, remoteAddress, remotePeer, isInbound, rtt);
        _sendConnID = sendID;
        _rcvConnID = rcvID;
        _sendCha = sendCha;
        _rcvCha = rcvCha;
        _sendHeaderEncryptKey1 = sendHdrKey1;
        _rcvHeaderEncryptKey1 = transport.getSSU2StaticIntroKey();
        _sendHeaderEncryptKey2 = sendHdrKey2;
        _rcvHeaderEncryptKey2 = rcvHdrKey2;
        _receivedMessages = new SSU2Bitfield(BITFIELD_SIZE, 0);
        _ackedMessages = new SSU2Bitfield(BITFIELD_SIZE, 0);
        _sentMessages = new ConcurrentHashMap<>(32);
        _sentMessagesLastExpired = _keyEstablishedTime;
        if (isInbound) {_receivedMessages.set(0);} // Prep for immediate ack of Session Confirmed
        // ACK 0 now sent in sendAck0() below
        else {_packetNumber.set(1);} // For outbound, SessionConfirmed is packet 0
        _ackTimer = new ACKTimer();
    }

    /**
     * <p>Send immediate ACK 0 of Session Confirmed. Inbound only.
     * Bundle relay tag if requested, see {@link InboundEstablishState2}.
     *
     * @since 0.9.62
     */
    void sendAck0() {
        if (!_isInbound) {return;}
        long tag = getWeRelayToThemAs();
        UDPPacket pkt = null;
        try {
            if (tag > 0) {
                SSU2Payload.Block block = new SSU2Payload.RelayTagBlock(tag);
                pkt = _transport.getBuilder2().buildPacket(Collections.<Fragment>emptyList(),
                                                           Collections.singletonList(block),
                                                           this);
                if (shouldLogDebug()) {_log.debug("Sending ACK 0 with tag " + tag + this);}
            } else {pkt = _transport.getBuilder2().buildACK(this);}
            _transport.send(pkt);
        } catch (IOException ioe) { /* build failed */ }
    }

    /**
     * <p>The version.
     *
     * @return 2, as this class implements SSU2
     */
    @Override
    public int getVersion() {return 2;}

    /**
     * <p>How much payload data can we shove in there?
     * This is 5 bytes too low for first or only fragment,
     * because the 9 byte I2NP header is included in that fragment.
     * Does NOT leave any room for acks with a full-size fragment.
     *
     * @return MTU - 68 (IPv4), MTU - 88 (IPv6)
     */
    @Override
    int fragmentSize() {
        // 20 + 8 + 16 + 3 + 5 + 16 = 68 (IPv4)
        // 40 + 8 + 16 + 3 + 5 + 16 = 88 (IPv6)
        return _mtu -
               (_remoteIP.length == 4 ? PacketBuilder2.MIN_DATA_PACKET_OVERHEAD : PacketBuilder2.MIN_IPV6_DATA_PACKET_OVERHEAD) -
               (SSU2Payload.BLOCK_HEADER_SIZE + DATA_FOLLOWON_EXTRA_SIZE);
    }

    /**
     * <p>Packet overhead
     * This is 5 bytes too high for first or only fragment,
     * because the 9 byte I2NP header is included in that fragment.
     * Does NOT leave any room for acks with a full-size fragment.
     *
     * @return 68 (IPv4), 88 (IPv6)
     */
    @Override
    int fragmentOverhead() {
        // 20 + 8 + 16 + 3 + 5 + 16 = 68 (IPv4)
        // 40 + 8 + 16 + 3 + 5 + 16 = 88 (IPv6)
        return (_remoteIP.length == 4 ? PacketBuilder2.MIN_DATA_PACKET_OVERHEAD : PacketBuilder2.MIN_IPV6_DATA_PACKET_OVERHEAD) +
               SSU2Payload.BLOCK_HEADER_SIZE + DATA_FOLLOWON_EXTRA_SIZE;
    }

    /**
     * <p>Overridden to use our version of ACKTimer, and to record that we heard
     * from this peer. A partial message is still evidence of life: the inactivity,
     * expiry and introduction decisions in UDPTransport and IntroductionManager
     * all read the receive time, and before this they only advanced when a whole
     * message was reassembled, so a peer whose fragments never completed looked
     * idle while it was sending.
     */
    @Override
    protected synchronized void messagePartiallyReceived(long now) {
        setLastReceiveTime(now);
        if (_wantACKSendSince <= 0) {
            _wantACKSendSince = now;
            _ackTimer.schedule();
        }
    }

    /**
     * <p>Expire complete or timed-out entries from _sentMessages.
     * <p>An entry is removed only when every fragment's message is complete or
     * expired, so it never expires early.  The whole map is covered in one pass,
     * as it was before the incremental cursor of f0471ca7dd: that cursor never
     * terminated early on a live peer (an in-flight message is neither complete
     * nor expired, so the scan ran to the end of the snapshot on every tick) and
     * only added a copy of the map's entries per tick.
     * <p>Only called from {@link #sweepSentMessages}, from the PacketPusher
     * thread or the transport's maintenance timer.  Failure detection is
     * unaffected: that is the "ahead &gt; BITFIELD_SIZE" check in
     * {@link #sweepSentMessages}, which runs on the same schedule.
     *
     * @param now current time, for the expiry test
     * @since 0.9.71+
     */
    private void expireSentMessages(long now) {
        if (shouldLogDebug())
            _log.debug("[SSU] Sweeping " + _sentMessages.size() + " pending ACKs to free their buffers");
        expireSentMessages(_sentMessages, now, _log);
    }

    /**
     * <p>One full sweep of a sent-but-unacked message map, removing every entry
     * whose fragments are all complete or expired.  Package-visible, and free
     * of peer state, so the extent of a single sweep is testable on its own.
     *
     * @param sentMessages packet number to the fragments sent with it, mutated
     *                     in place; a concurrent map in normal use
     * @param now current time, for the expiry test
     * @param log where to log what was removed, null to log nothing
     * @return the number of entries examined, which is the map's size when the
     *         sweep started - every removable entry is removed by this one call
     * @since 0.9.72+
     */
    static int expireSentMessages(Map<Long, List<PacketBuilder2.Fragment>> sentMessages, long now, Log log) {
        int examined = 0;
        entry:
        for (Map.Entry<Long, List<PacketBuilder2.Fragment>> entry : sentMessages.entrySet()) {
            examined++;
            Long key = entry.getKey();
            List<PacketBuilder2.Fragment> frags = entry.getValue();
            for (PacketBuilder2.Fragment f : frags) {
                OutboundMessageState state = f.state;
                // We only remove if ALL are complete or expired
                if (!state.isComplete() && !state.isExpired(now)) {continue entry;}
            }
            // The two-arg remove is a no-op if the ack path replaced the list
            // under us, so the entry is never dropped out from under a sender.
            if (sentMessages.remove(key, frags) && log != null && log.shouldDebug())
                log.debug("[SSU] Removed a finished message from the sent list -> Packet: " + key +
                          " * Fragments: " + frags.size());
        }
        return examined;
    }

    /**
     * <p>Sweep {@link #_sentMessages}, at most once per clean interval.
     * <p>Two callers, because one was not enough. The send path reaches a peer
     * only while it has outbound work, and a peer that runs out of work is taken
     * out of the send pool, so an idle peer's unacked entries went unswept for as
     * long as it stayed idle - each one pins its fragments, their message state
     * and the message buffer. The transport's maintenance timer sees every peer,
     * idle or not, so it calls this for them too. That also puts the "too many
     * unacknowledged packets" check below in front of an idle peer, which it never
     * reached while only the send path ran it.
     * <p>The interval shrinks as the map grows, and {@link #_sentMessagesLastExpired}
     * is written by whichever caller arrives first, so the two never sweep the same
     * peer twice in one interval.
     *
     * @param now the current clock reading in milliseconds
     * @since 0.9.72+
     */
    @Override
    void sweepSentMessages(long now) {
        long cleanTime = sentMessagesCleanInterval(_sentMessages.size(), _sentMessagesCleanTime);
        if (now >= _sentMessagesLastExpired + cleanTime) {
            _sentMessagesLastExpired = now;
            if (!_sentMessages.isEmpty()) {
                long ahead = unackedGap(_packetNumber.get(), _ackedMessages.getHighestSet());
                if (ahead > BITFIELD_SIZE) {
                    if (_log.shouldWarn())
                        _log.warn("[SSU] Too many unacknowledged packets -> Dropping the peer"
                                  + "\n* Unacknowledged packets: " + ahead
                                  + "\n* " + toShortString());
                    _transport.sendDestroy(this, REASON_FRAME_TIMEOUT);
                    _transport.dropPeer(this, true, "Too many unACKed packets");
                }
                expireSentMessages(now);
            }
        }
    }

    /**
     * <p>How far the peer's acknowledgements lag the next packet number we will
     * send, or -1 when the lag cannot be measured. An empty ACK bitfield reports
     * its highest acked packet as -1, a sentinel rather than a packet number:
     * subtracting it counts every packet sent since the session began, not the
     * distance the bitfield window has fallen behind, and would drop a peer that
     * has simply not acked anything yet.
     *
     * @param packetNumber the next packet number we will send
     * @param highestAcked the peer's highest acked packet number, -1 if it has
     *                     acked nothing
     * @return the packets between the two, or -1 when there is nothing to measure
     * @since 0.9.72+
     */
    static long unackedGap(long packetNumber, long highestAcked) {
        return highestAcked < 0 ? -1 : packetNumber - highestAcked;
    }

    /**
     * <p>How long to wait before sweeping a sent-message map of this size.
     * <p>The configured interval is halved above 50 entries and quartered above
     * 100, each with a floor, so a backlog is cleared promptly without turning the
     * sweep into a per-tick scan of a large map.
     *
     * @param sentSize entries the map holds now
     * @param baseMs the configured clean interval in ms, from the tuner property
     * @return the interval to honour before the next sweep, in ms
     * @since 0.9.72+
     */
    static long sentMessagesCleanInterval(int sentSize, long baseMs) {
        if (sentSize > 100)
            return Math.max(2000L, baseMs / 4);
        if (sentSize > 50)
            return Math.max(3000L, baseMs / 2);
        return baseMs;
    }

    /**
     * <p>Single-pass combined cleanup + send allocation, overriding the base class
     * to incorporate SSU2-specific _sentMessages cleanup and SessionConfirmed
     * retransmit logic.
     *
     * @param now current time in ms, used as the expiry base for the messages
     *            that are allocated here
     * @return messages to send, or null if none ready
     * @since 0.9.70+
     */
    @Override
    List<OutboundMessageState> finishAndAllocate(long now) {
        sweepSentMessages(now);

        List<OutboundMessageState> rv = super.finishAndAllocate(now);

        // SessionConfirmed retransmit check (from allocateSend override).
        // Run after super so cleanup still happens; discard send list if not ACKed.
        if (!_isInbound && _ackedMessages.getOffset() == 0 && !_ackedMessages.get(0) && !checkRetransmitSessionConfirmed(now, false)) {
            return null;
        }
        return rv;
    }

    /**
     * <p>Only call for outbound, if we don't have ack 0 yet.
     *
     * @param now the current time in ms for the retransmit timer
     * @param force ignore timer, always send
     * @return success, false if total fail
     * @since 0.9.55 split out from above
     */
    private boolean checkRetransmitSessionConfirmed(long now, boolean force) {
        boolean rv = checkRetransmitSessionConfirmed2(now, force);
        if (!rv) {
            // pulled out from synch block below to avoid deadlock
            if (_log.shouldWarn()) {
                _log.warn("[SSU] Retransmission failure -> No SessionConfirmed ACK received"
                          + "\n* " + toShortString());
            }
            UDPPacket pkt = null;
            try {
                pkt = _transport.getBuilder2().buildSessionDestroyPacket(SSU2Util.REASON_FRAME_TIMEOUT, this);
                _transport.send(pkt);
            } catch (IOException ioe) { /* build failed */ }
            _transport.dropPeer(this, true, "No SessionConfirmed ACK received");
        }
        return rv;
    }

    /**
     * <p>Only call for outbound, if we don't have ack 0 yet.
     *
     * @param now the current time in ms for the retransmit timer
     * @param force ignore timer, always send
     * @return success, false if total fail
     * @since 0.9.65 split out from above
     */
    private boolean checkRetransmitSessionConfirmed2(long now, boolean force) {
        UDPPacket[] packets = null;
        synchronized(this) {
            if (_sessConfForReTX != null) {
                // retransmit Session Confirmed when it's time
                if (force || _sessConfSentTime + (OutboundEstablishState.RETRANSMIT_DELAY << (_sessConfSentCount - 1)) < now) {
                    if (_sessConfSentCount >= MAX_SESS_CONF_RETX) {
                        // note: we generally won't get here, because the first outbound message will timeout before this
                        // and close the session in super.finishMessages()
                        _sessConfForReTX = null;
                        return false;
                    }
                    _sessConfSentCount++;
                    _sessConfSentTime = now;
                    packets = getRetransmitSessionConfirmedPackets();
                }
            }
        }
        if (packets != null) {
            if (shouldLogDebug()) {_log.debug("[SSU] Retransmitting SessionConfirmed" + this);}
            for (int i = 0; i < packets.length; i++) {_transport.send(packets[i]);}
        }
        return true;
    }

    /**
     * <p>Next outbound packet number,
     * starts at 1 for Alice (0 is Session Confirmed) and 0 for Bob.
     * The packet number is a 4-byte header field and doubles as the ChaCha20
     * and Poly1305 nonce, so the session must not outlive the number space -
     * wrapping would silently reuse keystream and the Poly1305 key.
     * A busy router can burn 2^32 numbers in hours, hence the guard.
     * Leaves 256 numbers of headroom for the destroy packets sent after death.
     *
     * @return the next packet number
     * @throws IOException if the number space is exhausted, killing the session
     * so the caller re-handshakes with fresh keys
     */
    public long getNextPacketNumber() throws IOException {
         if (_dead) {
             IOException ioe = new IOException("Peer is dead: [" + _shortHash + "]");
             if (shouldLogDebug()) {_log.debug("Router [" + _shortHash + "] is dead -> Cannot forward packet");}
             throw ioe;
         }
         long n = _packetNumber.getAndIncrement();
         if (n > MAX_PACKET_NUMBER) {
             IOException ioe = new IOException("Packet number space exhausted, " +
                                               "re-handshake required: [" + _shortHash + "]");
             if (shouldLogDebug())
                 _log.debug("Router [" + _shortHash + "] packet number exhausted -> No packet");
             throw ioe;
         }
         return n;
    }

    /**
     * <p>For PeerStateDestroyed only, after we are dead.
     * @return the next packet number no throw
     * @since 0.9.57
     */
    protected long getNextPacketNumberNoThrow() {return _packetNumber.getAndIncrement();}

    /**
     * <p>The send connection ID.
     * For PeerStateDestroyed only, after we are dead.
     *
     * @return the send conn i d
     */
    public long getSendConnID() {return _sendConnID;}
    /**
     * <p>Caller must sync on returned object when encrypting.
     * @return the send cipher
     */
    public CipherState getSendCipher() {return _sendCha;}
    /**
     * <p>The send header encryption key 1.
     * Caller must sync on returned object when encrypting.
     *
     * @return the send header encrypt key1
     */
    public byte[] getSendHeaderEncryptKey1() {return _sendHeaderEncryptKey1;}
    /**
     * <p>The send header encryption key 2.
     * Caller must sync on returned object when encrypting.
     *
     * @return the send header encrypt key2
     */
    public byte[] getSendHeaderEncryptKey2() {return _sendHeaderEncryptKey2;}
    /**
     * <p>Record why the peer was destroyed, for the Destroy message.
     *
     * @since 0.9.57
     */
    public void setDestroyReason(int reason) {_destroyReason = reason;}

    /**
     * <p>The connection ID we expect to receive packets with.
     * @return the receive connection ID
     */
    long getRcvConnID() {return _rcvConnID;}
    /**
     * <p>The first header encryption key for received packets.
     * @return the receive header key 1
     */
    byte[] getRcvHeaderEncryptKey1() {return _rcvHeaderEncryptKey1;}
    /**
     * <p>The second header encryption key for received packets.
     * @return the receive header key 2
     */
    byte[] getRcvHeaderEncryptKey2() {return _rcvHeaderEncryptKey2;}

    /**
     * <p>The destroy reason, for PeerStateDestroyed only, after we are dead.
     *
     * @return 0 (REASON_UNSPEC) if unset
     * @since 0.9.57 for PeerStateDestroyed
     */
    int getDestroyReason() {return _destroyReason;}

    /**
     * <p>The inbound cipher state, paired with the peer's first header key.
     *
     * @return the inbound payload cipher state
     * @since 0.9.57 for PeerStateDestroyed
     */
    CipherState getRcvCipher() {return _rcvCha;}

    /**
     * <p>For initialization by IES2/OES2 only.
     *
     * @param ip our address as the peer will see it, 4 or 16 bytes
     * @param port our port as the peer will see it
     */
    void setOurAddress(byte[] ip, int port) {_ourIP = ip; _ourPort = port;}

    /**
     * <p>As received in the Address Block in the handshake,
     * or subsequently in the data phase.
     * Unvalidated.
     * Also, if a transient IPv6 address, may be deprecated and not match
     * our current non-deprecated IPv6 address.
     *
     * @return our address as the peer sees it, 4 or 16 bytes, or null if unset
     */
    byte[] getOurIP() {return _ourIP;}


    /**
     * <p>As received in the Address Block in the handshake,
     * or subsequently in the data phase.
     * Unvalidated.
     *
     * @return our port as the peer sees it, or 0 if unset
     */
    int getOurPort() {return _ourPort;}

    /**
     * <p>Bitfield of messages received from the peer.
     * @return the received messages
     */
    public SSU2Bitfield getReceivedMessages() {
        synchronized(this) {
            _wantACKSendSince = 0; // cancel the ack timer
            _lastACKSend = _context.clock().now();
        }
        return _receivedMessages;
    }

    /**
     * <p>Whether we owe the peer an ACK block, that is, a message received and not
     * yet acknowledged.
     * <p>Read-only, unlike {@link #getReceivedMessages()} - that one cancels the
     * ACK timer and stamps the send time because it is called as a block goes out,
     * so asking this question must not quietly drop a pending acknowledgement.
     *
     * @return true if there is an ACK block waiting for this peer
     * @since 0.9.72+
     */
    boolean hasAcksToSend() {
        return _receivedMessages.getHighestSet() >= 0;
    }

    /**
     * <p>Bitfield of messages acknowledged to the peer.
     * @return the acked messages
     */
    public SSU2Bitfield getAckedMessages() {return _ackedMessages;}

    /**
     * <p>Receives and decrypts the given packet.
     *
     * @param packet fully encrypted, header and body decryption will be done here
     */
    void receivePacket(UDPPacket packet) {
        receivePacket(packet.getRemoteHost(), packet);
    }

    /**
     * <p>The row for a packet that decrypted under this session's keys but whose
     * header names a type other than data. The type is named in words with the
     * byte beside it: a bare {@code Type: 57} is only readable with the SSU2
     * spec open, and 210 of those rows in 11h28m on a live router named no type
     * a reader could act on.
     *
     * @param from the address the packet arrived on, as this peer state renders it
     * @param type the header type byte, 0 to 255
     * @param len the packet's length in bytes
     * @return the row on two lines - the finding and its source, then the type
     *         and the size
     * @since 0.9.72+
     */
    static String nonDataRow(String from, int type, int len) {
        return "[SSU] Data packet with a non-data header type -> Dropped" +
               " * From: " + from +
               "\n* Type: " + SSU2Util.headerTypeLabel(type) + " * Size: " + len + " bytes";
    }

    /**
     * <p>From different than expected source IP/port.
     *
     * @param from source address the packet did not come from; a mismatch
     * causes the packet to be dropped
     * @param packet fully encrypted, header and body decryption will be done here
     * @since 0.9.55
     */
    void receivePacket(RemoteHostId from, UDPPacket packet) {
        DatagramPacket dpacket = packet.getPacket();
        byte[] data = dpacket.getData();
        int off = dpacket.getOffset();
        int len = dpacket.getLength();
        // Build the " from: <host>" suffix only inside a branch that is about to
        // log it. This runs per inbound packet and formatting the host is not free.
        try {
            SSU2Header.Header header = SSU2Header.trialDecryptShortHeader(packet, _rcvHeaderEncryptKey1, _rcvHeaderEncryptKey2);
            if (header == null) {
                // Java I2P thru 0.9.55 would send 35-39 byte ping packets
                // Java I2P thru 0.9.56 retransmits session confirmed with 1-2 byte packets
                if (len > 2 && len < 35 && shouldLogDebug()) {
                    _log.debug("[SSU] Inbound packet too short for a header -> Ignored" +
                               "\n* From: " + from + " * Size: " + len + " bytes" + this);
                }
                return;
            }
            if (header.getDestConnID() != _rcvConnID) {
                if (shouldLogDebug()) {
                    _log.debug("[SSU] Wrong destination connection ID -> Ignored" +
                               "\n* From: " + from + " * Size: " + len + " bytes" +
                               "\n* Packet header: " + header + this);
                } else if (_log.shouldDebug()) {
                    _log.debug("[SSU] Wrong destination connection ID -> Ignored * From: " + from);
                }
                if (!_isInbound && _ackedMessages.getOffset() == 0 && !_ackedMessages.get(0)) {
                    // This was probably a retransmitted session created, sent with k_header_1 = bob's intro key,
                    // and we're attempting to decrypt with our intro key. Resend SessionConfirmed in response
                    checkRetransmitSessionConfirmed(_context.clock().now(), true);
                    // Or the session closed and we never got its termination, and this
                    // is a new session request from the same peer. Not untangled here:
                    // the packet is dropped, and the peer's own retransmit runs against
                    // a session we are already tearing down
                }
                return;
            }
            if (header.getType() != DATA_FLAG_BYTE) {
                // Throttled: a confused or spoofed peer sends these at packet rate.
                // One key for both forms - it is a single condition, and the
                // suppressor has to see every occurrence to count the burst.
                // One row for both forms: the state object this method used to append
                // has no toString() override, so it printed an identity hash.
                _log.warnThrottled("ssu-bad-data-packet",
                                   nonDataRow(from.toString(), header.getType() & 0xff, len));
                // Track bad packets for repeat offender detection (skip if already blocklisted).
                // Charge the strike to the address the packet arrived on: the hosts in the
                // peer's own RouterInfo are the peer's to write, and banning one of them lets
                // the peer get a stranger's address blocked while its own stays clean. The
                // peer hash goes along for the BanLogger's caps and version only.
                byte[] badIP = from.getIP();
                if (badIP != null) {
                    String badStr = Addresses.toString(badIP);
                    if (!_context.blocklist().isBlocklisted(badStr)) {
                        _context.banlist().badPacket(_remotePeer, null, badStr);
                    }
                }
                // Not recovered. A non-data header on a session already in the data
                // phase is a stale or forged packet, so it is dropped and the peer's
                // own handshake timers catch up. What a recovery would have to tell
                // apart, if one is ever added: inbound, a retransmitted
                // SessionConfirmed, whose ACK could be sent again; outbound with the
                // SessionConfirmed still unacked, a retransmitted SessionCreated,
                // answered by resending the SessionConfirmed; or a session that closed
                // without our seeing its Termination and this is a fresh Session
                // Request or Token Request
                return;
            }
            long n = header.getPacketNumber();
            // read before decrypt/process: the trial-decrypted Header is thread scratch
            boolean ackImmediate = (header.data[SHORT_HEADER_FLAGS_OFFSET] & 0x01) != 0;
            SSU2Header.acceptTrialDecrypt(packet, header);
            synchronized (_rcvCha) {
                _rcvCha.setNonce(n);
                // decrypt in-place
                _rcvCha.decryptWithAd(header.data, data, off + SHORT_HEADER_SIZE, data, off + SHORT_HEADER_SIZE, len - SHORT_HEADER_SIZE);
            }
            if (_receivedMessages.set(n)) {
                synchronized(this) {_packetsReceivedDuplicate++;}
                if (shouldLogDebug()) {
                    _log.debug("[SSU] Duplicate packet -> Packet: " + n + " * From: " + from +
                               " * Router: " + shortRouterTag());
                }
                return;
            }

            int payloadLen = len - (SHORT_HEADER_SIZE + MAC_LEN);
            if (shouldLogDebug()) {
                _log.debug("[SSU] New packet -> Size: " + len + " bytes * Packet: " + n +
                           " * From: " + from + " * Router: " + shortRouterTag());
            }
            SSU2Payload.processPayload(_context, this, data, off + SHORT_HEADER_SIZE, payloadLen, false, from);
            packetReceived(payloadLen);

            if (!_dead) {
                // Connection Migration
                // We process packets regardless of source.
                // This is after all the header checks, decryption, and payload processing.
                // Any failures will have thrown or returned before here.
                // Path Response callback is before this and will reset the state if successful.

                // Decided under the migration lock, sent outside it: the build
                // allocates a packet number and runs ChaCha20Poly1305, and the send
                // blocks when the endpoint queue is full, so a second receive thread
                // for this peer must not queue behind either
                UDPPacket challenge;
                boolean limitSending;
                synchronized(_migrationLock) {
                    if (_migrationState == MigrationState.MIGRATION_STATE_NONE) {
                        challenge = handleMigrationNone(from, n, packet);
                    } else if (_migrationState == MigrationState.MIGRATION_STATE_PENDING) {
                        challenge = handleMigrationPending(from, packet);
                    } else {
                        challenge = null;
                    }
                    // A challenge is outstanding exactly while the state is pending -
                    // every handler that gives up resets it to none, and a refused
                    // migration must not freeze the verified path
                    limitSending = _migrationState == MigrationState.MIGRATION_STATE_PENDING;
                }
                if (challenge != null)
                    _transport.send(challenge);
                if (limitSending) {pathUnverified();}
            } //// !_dead

            if (ackImmediate) {_ackTimer.scheduleImmediate();}
        } catch (PayloadFaultException pfe) {
            reportBlockFault(pfe, from);
        } catch (Exception e) {
            // Debug, not warn: an unparseable packet is remote junk, triggerable
            // per packet, and the frames are our own receive path. The debug
            // branch called _log.warn(), so enabling debug attached a stack trace.
            if (shouldLogDebug()) {
                _log.debug("[SSU] Unparseable packet from " + from + " -> Dropping it, " + len +
                           " bytes, " + DataHelper.messageOf(e));
            }
        }
    }

    /**
     * <p>Report and charge one payload block that was wrong on its face.
     * <p>
     * Unlike the unparseable-packet case above, this one is not a mystery: the
     * block parsed far enough to say what is wrong with it, and what is wrong is
     * something the peer wrote. So it is reported at WARN, throttled, and the peer
     * is charged for it. The strike goes to the address the packet arrived on, as
     * for a bad data packet above - the hosts in the peer's own RouterInfo are the
     * peer's to write, and banning one of them lets the peer get a stranger's
     * address blocked while its own stays clean.
     *
     * @param pfe the fault, naming the block and what is wrong with it
     * @param from source address the packet came from, or null if unknown
     */
    private void reportBlockFault(PayloadFaultException pfe, RemoteHostId from) {
        _context.statManager().addRateData("udp.blockRejected", 1);
        if (_log.shouldWarn()) {
            _log.warnThrottled("ssu-bad-block",
                               "[SSU] Rejecting a payload block -> " + pfe.getFault().words() +
                               " * Peer [" + _remotePeer.toShortBase64() + ']');
        }
        byte[] ip = from != null ? from.getIP() : null;
        if (ip == null) {return;}
        String ipStr = Addresses.toString(ip);
        if (!_context.blocklist().isBlocklisted(ipStr)) {
            _context.banlist().protocolFault(_remotePeer, null, ipStr);
        }
    }

    /**
     * <p>Connection migration attempt while in MIGRATION_STATE_NONE.
     * <p>
     * A packet from a host different from the current remote host starts a
     * migration only when it passes the pure {@link #shouldInitiateMigration}
     * classifier (IP family match, highest-set ordering rule, validated source).
     * Path Response processing happens earlier in receivePacket, so a completed
     * migration has already reset the state before this runs. Sending is limited
     * only while a challenge is actually outstanding; a refused migration must
     * not freeze the verified path.
     * <p>
     * Must be called with {@code _migrationLock} held.
     *
     * @param from source address of the received packet, or null
     * @param n packet (sequence) number of the received packet
     * @param packet the received packet (source address used for the challenge)
     * @return the challenge the caller must send after releasing the lock, or null
     *         if no migration started or the packet could not be built
     * @since 0.9.71+
     */
    private UDPPacket handleMigrationNone(RemoteHostId from, long n, UDPPacket packet) {
        if (from != null && !from.equals(_remoteHostId)) {
            // QUIC: Must be highest set to protect against reordered packets
            boolean ipFamilyMatch = from.getIP().length == _remoteHostId.getIP().length;
            boolean isHighestSet = n == _receivedMessages.getHighestSet();
            boolean validPort = TransportUtil.isValidPort(from.getPort());
            boolean validIP = _transport.isValid(from.getIP());
            if (shouldInitiateMigration(ipFamilyMatch, isHighestSet, validPort, validIP)) {
                // send challenge
                if (shouldLogDebug()) {
                    _log.debug("[SSU] Starting connection migration to " + from + ' ' + this);
                }
                _migrationState = MigrationState.MIGRATION_STATE_PENDING;
                _migrationStarted = _context.clock().now();
                _migrationNextSendTime = _migrationStarted + PATH_CHALLENGE_DELAY;
                // Aimed at the same host id as the attempt it replaces, so the
                // challenge that attempt sent went to the address being verified
                // here, and a late reply to it still proves that path. A different
                // host id makes the old challenge proof of nothing.
                if (from.equals(_pendingRemoteHostId)) {
                    if (_pathChallengeData != null) {
                        _prevPathChallengeData = _pathChallengeData;
                    }
                } else {
                    _prevPathChallengeData = null;
                }
                _pathChallengeData = new byte[8];
                _context.random().nextBytes(_pathChallengeData);
                _pathChallengeSendCount = 1;
                _pendingRemoteHostId = from;
                UDPPacket challenge = buildPathChallenge(packet.getPacket().getAddress(), from.getPort());
                setLastSendTime(_migrationStarted);
                return challenge;
            } else {
                // don't attempt to switch
                if (shouldLogDebug()) {_log.debug("[SSU] Not migrating connection to " + from + ' ' + this);}
            }
        }
        return null;
    }

    /**
     * <p>Connection migration attempt while in MIGRATION_STATE_PENDING.
     * <p>
     * The packet source is classified by the pure {@link #decidePendingMigration}
     * method. This method applies the side effects (cancel/timeout state reset,
     * path-challenge retransmission with exponential backoff).
     * <p>
     * Must be called with {@code _migrationLock} held.
     *
     * @param from source address of the received packet, or null
     * @param packet the received packet (source address used for retransmission)
     * @return the challenge the caller must send after releasing the lock, or null
     *         if this packet earns no retransmission
     * @since 0.9.71+
     */
    private UDPPacket handleMigrationPending(RemoteHostId from, UDPPacket packet) {
        boolean shouldLog = shouldLogDebug() || _log.shouldWarn();
        long now = _context.clock().now();
        switch (decidePendingMigration(now,
                                       from != null && from.equals(_remoteHostId),
                                       from != null && from.equals(_pendingRemoteHostId),
                                       _migrationStarted, _pathChallengeSendCount, _migrationNextSendTime)) {
            case CANCEL:
                // packet from the current remote host, abort the migration
                _migrationState = MigrationState.MIGRATION_STATE_NONE;
                _pathChallengeData = null;
                _prevPathChallengeData = null;
                pathVerified();
                if (shouldLogDebug()) {_log.debug("[SSU] Cancelling connection migration" + this);}
                break;
            case EXPIRED:
                // time or retransmission budget exceeded. The challenge is kept as
                // the superseded one: its reply may still be on its way, and the
                // next attempt normally aims at the same host id.
                _migrationState = MigrationState.MIGRATION_STATE_NONE;
                _prevPathChallengeData = _pathChallengeData;
                _pathChallengeData = null;
                pathVerified();
                if (shouldLog) {
                    _log.debug("[SSU] Connection migration expired -> Keeping the current address"
                               + "\n* " + toShortString());
                }
                break;
            case RETRANSMIT:
                if (shouldLogDebug()) {
                    _log.debug("[SSU] Connection migration pending, received another packet from " + from + ' ' + this);
                }
                _migrationNextSendTime = now + (PATH_CHALLENGE_DELAY << _pathChallengeSendCount);
                _pathChallengeSendCount++;
                setLastSendTime(now);
                return buildPathChallenge(packet.getPacket().getAddress(), from.getPort());
            case STILL_WAITING:
                if (shouldLogDebug()) {
                    _log.debug("[SSU] Connection migration pending, received another packet from " + from + ' ' + this);
                }
                break;
            case THIRD_ADDRESS:
                if (shouldLogDebug()) {
                    _log.debug("[SSU] Connection migration pending, received packet from 3rd address " + from + ' ' + this);
                }
                break;
            default:
                break;
        }
        return null;
    }

    /**
     * <p>Decide whether a packet from a new source address may initiate a
     * connection migration while the connection is in MIGRATION_STATE_NONE.
     * <p>
     * The source IP family must match the current remote host, the packet must
     * be the highest sequence received so far (QUIC ordering rule, protects
     * against reordered packets driving a migration to an attacker-chosen
     * address), and the source must pass both port and address validation.
     *
     * @param ipFamilyMatch true if the source IP family matches the current remote host
     * @param isHighestSet true if the packet is the highest sequence received so far
     * @param validPort true if the source port is valid
     * @param validIP true if the source IP passes transport address validation
     * @return a boolean indicating whether to start the migration challenge
     * @since 0.9.71+
     */
    static boolean shouldInitiateMigration(boolean ipFamilyMatch, boolean isHighestSet, boolean validPort, boolean validIP) {
        return ipFamilyMatch && isHighestSet && validPort && validIP;
    }

    /**
     * <p>Classify what to do with a packet received while the connection is in
     * MIGRATION_STATE_PENDING. Pure decision; side effects are applied by the
     * caller. Order of precedence: the current remote host wins (cancel), the
     * timeout/send-budget check wins over retransmission.
     *
     * @param now current time ms
     * @param fromIsRemote true if the source is the current (pre-migration) remote host
     * @param fromIsPending true if the source is the pending migration target
     * @param migrationStarted ms at which the migration was started
     * @param sendCount number of path challenges already sent
     * @param nextSendTime ms at which the next retransmission is due
     * @return the pending-migration action to take
     * @since 0.9.71+
     */
    static MigrationPendingDecision decidePendingMigration(long now, boolean fromIsRemote, boolean fromIsPending,
                                                           long migrationStarted, long sendCount, long nextSendTime) {
        if (fromIsRemote)
            return MigrationPendingDecision.CANCEL;
        if (now > migrationStarted + MAX_PATH_CHALLENGE_TIME ||
            sendCount > MAX_PATH_CHALLENGE_SENDS)
            return MigrationPendingDecision.EXPIRED;
        if (fromIsPending)
            return now > nextSendTime ? MigrationPendingDecision.RETRANSMIT : MigrationPendingDecision.STILL_WAITING;
        return MigrationPendingDecision.THIRD_ADDRESS;
    }

    /**
     * <p>Does this path response answer a challenge we sent to the pending host?
     * <p>Two challenges count, not one. A peer with two sockets answers the
     * challenge we replaced while its reply was in flight, and that reply is the
     * same proof of the path - the superseded value was sent to the address this
     * migration is verifying, which is why it is only kept while the target has
     * not changed. Dropping the late reply is what let one peer re-arm the same
     * losing migration 4,954 times in 12.5 minutes without ever adopting its port.
     * <p>Pure, so the two-challenge window can be pinned without a session.
     *
     * @param data the challenge echoed by the response, any length
     * @param current challenge of the current attempt, null when none is outstanding
     * @param previous challenge of the attempt this one replaced, null when not kept
     * @return true if the response echoes either challenge
     * @since 0.9.72+
     */
    static boolean answersPendingChallenge(byte[] data, byte[] current, byte[] previous) {
        return (current != null && DataHelper.eq(data, current)) ||
               (previous != null && DataHelper.eq(data, previous));
    }

    /**
     * <p>Builds the path challenge for the migration in progress, or null if it
     * could not be built.
     * <p>Built here and sent by the caller once it has released
     * {@code _migrationLock}. The build allocates a packet number and runs
     * ChaCha20Poly1305, and the send blocks when the endpoint queue is full, so
     * neither belongs in the lock another receive thread for this peer waits on.
     * <p>Called with {@code _migrationLock} held - it reads the challenge data
     * that lock guards.
     *
     * @param toIP the address to probe
     * @param toPort the port to probe
     * @return the packet to send, or null if it could not be built
     */
    private UDPPacket buildPathChallenge(InetAddress toIP, int toPort) {
        if (shouldLogDebug()) {
            _log.debug("[SSU] Sending path challenge to " + toIP.getHostAddress() + ':' + toPort + this);
        }
        List<SSU2Payload.Block> blocks = new ArrayList<>(3);
        blocks.add(new SSU2Payload.DateTimeBlock(_context));
        blocks.add(new SSU2Payload.AddressBlock(toIP.getAddress(), toPort));
        blocks.add(new SSU2Payload.PathChallengeBlock(_pathChallengeData));
        try {
            UDPPacket packet = _transport.getBuilder2().buildPacket(Collections.<Fragment>emptyList(),
                                                                     blocks, this);
            // fix up IP/port
            DatagramPacket pkt = packet.getPacket();
            pkt.setAddress(toIP);
            pkt.setPort(toPort);
            return packet;
        } catch (IOException ioe) {
            // Build failure: the caller sends nothing, and the next packet from
            // that address starts the probe again
            return null;
        }
    }

    /**
     * <p>Process a received DateTime block.
     */
    public void gotDateTime(long time) {
        // super adds CLOCK_SKEW_FUDGE that doesn't apply here
        adjustClockSkew((_context.clock().now() - time) - getClockSkewFudge());
    }

    /**
     * <p>Process a received Options block.
     * <p>
     * Ignored. The specification allows an OPTIONS block in the data phase, to
     * update the padding parameters of a live session, and we neither negotiate
     * padding over SSU2 nor send such a block ourselves, so there is nothing to do
     * with the bytes. A block too short to hold the options at all never reaches
     * this callback: the parser rejects it as a
     * {@link PayloadFaultException} first, and that is what gets reported and
     * charged, in {@link #reportBlockFault}.
     *
     * @param options the option bytes, unused
     * @param isHandshake always false here, this state is past the handshake
     */
    public void gotOptions(byte[] options, boolean isHandshake) {
        // No-op - intentionally empty
    }

    /**
     * <p>Process a received RouterInfo block, storing and possibly flooding it.
     */
    public void gotRI(RouterInfo ri, boolean isHandshake, boolean flood) throws DataFormatException {
        if (shouldLogDebug()) {
            _log.debug("Received RouterInfo in data phase " + ri + this);
        }
        if (ri.getPublished() < 0) {
            throw new DataFormatException("Invalid RouterInfo publication date [" +
                                           ri.getIdentity().calculateHash().toShortBase64() + "]");
        }
        try {
            Hash h = ri.getHash();
            if (h.equals(_context.routerHash())) {return;}
            String hash = h.toShortBase64();
            RouterInfo old = _context.netDb().store(h, ri);
            if (flood && !ri.equals(old)) {
                FloodfillNetworkDatabaseFacade fndf = (FloodfillNetworkDatabaseFacade) _context.netDb();
                if ((old == null || ri.getPublished() > old.getPublished()) &&
                    fndf.floodConditional(ri)) {
                    if (shouldLogDebug()) {
                        _log.debug("Flooded RouterInfo [" + hash + "]");
                    }
                } else {
                    if (shouldLogDebug()) {
                        _log.debug("Declined flooding RouterInfo [" + hash + "]");
                    }
                }
            }
        } catch (IllegalArgumentException iae) {
            if (shouldLogDebug()) {_log.debug("RouterInfo store failure: " + ri, iae);}
            else if (_log.shouldWarn()) {
                _log.warn(netDbStoreRow(ri.getHash().toShortBase64(), DataHelper.messageOf(iae)));
            }
        }
    }

    /**
     * <p>The row for a RouterInfo the netdb refused to store, with the reason in this
     * row's own words rather than the netdb's.
     * <p>The exception message is built inside the netdb for the netdb's rows, and
     * pasted onto this one it repeats the finding: the wrapper says the store was
     * invalid, which is what this row's subject already says, and most reasons lead
     * with "&lt;caps&gt; Router [id] -> finding", so one line names the same router twice and
     * carries two arrows - the second burying the finding behind the first, which is
     * the one thing the spine is for. Measured over 13h30m on a live router: 690 such
     * rows, 220 of them naming one router twice.
     * <p>Two bare capability class names are a check's name, not a finding, so they are
     * replaced with the words the ban row for the same rule already uses.
     * <p>Pure decision - no state, safe for unit tests.
     *
     * @param shortHash the router's 6-character base64 hash, as the row names it
     * @param message the store rejection's message, may be null
     * @return the row, one line, never null
     * @since 0.9.72+
     */
    static String netDbStoreRow(String shortHash, String message) {
        String reason = KademliaNetworkDatabaseFacade.stripStoreWrapper(message);
        String head = "Failed NetDBStore of RouterInfo [" + shortHash + "] -> ";
        // The netdb's own reasons lead with the class letters, the router, and a second
        // arrow. Keep the class letters as a segment and the finding as the outcome, and
        // let the row's own hash stand for the router.
        String lead = " Router [" + shortHash + "] -> ";
        int at = reason.indexOf(lead);
        if (at >= 0) {
            String caps = reason.substring(0, at);
            String finding = reason.substring(at + lead.length());
            return head + finding + (caps.isEmpty() ? "" : " * Caps: " + caps);
        }
        if (reason.equals("LU Router")) {
            return head + "Low bandwidth tier and unreachable * Caps: LU";
        }
        if (reason.equals("XG Router")) {
            return head + "Unlimited bandwidth, no tunnels * Caps: XG";
        }
        return head + reason;
    }

    /**
     * <p>Process a received RouterInfo fragment block.
     */
    public void gotRIFragment(byte[] data, boolean isHandshake, boolean flood, boolean isGzipped, int frag, int totalFrags) {
        throw new IllegalStateException("RouterInfo fragment in Data phase");
    }

    /**
     * <p>Process a received Address block, recording our external address as this
     * peer sees it.
     * <p>Checked before it is stored. The value is the peer's claim about us, and
     * it is read back as the address to peer-test and compared against the address
     * we advertise, so a loopback or link-local claim from a misconfigured peer
     * would otherwise be used as our own public address.
     *
     * @param ip the address the peer sees us at, may be null
     * @param port the port the peer sees us at
     */
    public void gotAddress(byte[] ip, int port) {
        if (ip == null || !_transport.isValid(ip) || !TransportUtil.isValidPort(port)) {
            if (_log.shouldWarn())
                _log.warnThrottled("ssu-address-block-" + _remotePeer.toShortBase64(),
                                   "[SSU] Peer reported an unusable external address -> Ignoring it"
                                   + "\n* Reported: " + Addresses.toString(ip, port)
                                   + "\n* " + toShortString());
            return;
        }
        _ourIP = ip;
        _ourPort = port;
    }

    /**
     * <p>Process a received RelayTagRequest block, offering a relay tag if possible.
     */
    public void gotRelayTagRequest() {
        if (shouldLogDebug()) {_log.debug("[SSU] Received RELAY TAG REQUEST " + this);}
        long tag = getWeRelayToThemAs();
        if (tag <= 0 && _transport.canIntroduce(isIPv6())) {
            tag = 1 + _context.random().nextLong(EstablishmentManager.MAX_TAG_VALUE);
            setWeRelayToThemAs(tag);
            _transport.getIntroManager().add(this);
        }
        if (tag > 0) {
            SSU2Payload.Block block = new SSU2Payload.RelayTagBlock(tag);
            UDPPacket pkt = null;
            try {
                pkt = _transport.getBuilder2().buildPacket(Collections.<Fragment>emptyList(),
                                                                     Collections.singletonList(block),
                                                                     this);
                _transport.send(pkt);
            } catch (IOException ioe) { /* build failed */ }
        }
    }

    /**
     * <p>Process a received RelayTag block.
     */
    public void gotRelayTag(long tag) {
        long old = getTheyRelayToUsAs();
        if (old != 0) {
            if (_log.shouldWarn()) {
                _log.warn("[SSU] Peer re-sent its relay tag -> Keeping the one already recorded"
                          + "\n* New tag: " + tag + " * Previous tag: " + old
                          + "\n* " + toShortString());
            }
            return;
        }
        setTheyRelayToUsAs(tag);
        _transport.getIntroManager().add(this);
    }

    /**
     * <p>Process a received RelayRequest block.
     */
    public void gotRelayRequest(byte[] data) {
        _transport.getIntroManager().receiveRelayRequest(this, data);
        // Relay blocks are ACK-eliciting
        messagePartiallyReceived();
    }

    /**
     * <p>Process a received RelayResponse block.
     */
    public void gotRelayResponse(int status, byte[] data) {
        _transport.getIntroManager().receiveRelayResponse(this, status, data);
        // Relay blocks are ACK-eliciting
        messagePartiallyReceived();
    }

    /**
     * <p>Process a received RelayIntro block.
     */
    public void gotRelayIntro(Hash aliceHash, byte[] data) {
        _transport.getIntroManager().receiveRelayIntro(this, aliceHash, data);
        // Relay blocks are ACK-eliciting
        messagePartiallyReceived();
    }

    /**
     * <p>Process a received PeerTest block.
     */
    public void gotPeerTest(int msg, int status, Hash h, byte[] data) {
        _transport.getPeerTestManager().receiveTest(_remoteHostId, this, msg, status, h, data);
        // Peer Test block is ACK-eliciting
        messagePartiallyReceived();
    }

    /**
     * <p>Process a received Token block.
     */
    public void gotToken(long token, long expires) {
        if (shouldLogDebug()) {
            _log.debug("[SSU] Received TOKEN block: " + token + " expires " + DataHelper.formatTime(expires) + this);
        }
        _transport.getEstablisher().addOutboundToken(_remoteHostId, token, expires);
    }

    /**
     * <p>Process a received I2NP block.
     */
    public void gotI2NP(I2NPMessage msg) {
        if (shouldLogDebug()) {_log.debug("[SSU] Received I2NP block: " + msg);}
        // 9 byte header
        int size = msg.getMessageSize() - 7;
        long messageId = msg.getUniqueId();
        messageFullyReceived(messageId, size);
        if (_transport.getInboundFragments().messageReceived(messageId)) {
            _context.statManager().addRateData("udp.ignoreRecentDuplicate", 1);
            if (shouldLogDebug()) {
                _log.debug("[SSU] Received duplicate message (MsgID " + messageId + ")" + this);
            }
            return;
        }
        // complete message, reassembled and delivered here
        _transport.messageReceived(msg, null, _remotePeer, 0, size);
    }

    /**
     * <p>Process a received Fragment block.
     */
    public void gotFragment(byte[] data, int off, int len, long messageId, int frag, boolean isLast) throws DataFormatException {
        if (shouldLogDebug()) {
            _log.debug("[SSU] Received a FRAGMENT block -> Message " + messageId + " fragment " + frag +
                       "\n* Size: " + len + " bytes" +
                       " * Last fragment: " + (isLast ? "Yes" : "No") +
                       " * From: [" + _shortHash + "]");
        }

        InboundMessageState state;
        boolean messageComplete = false;
        boolean messageExpired = false;
        boolean messageDup;

        synchronized (_inboundLock) {
            state = _inboundMessages.get(messageId);
            if (state == null) {
                // Use Bloom filter to avoid creating state unnecessarily
                messageDup = _transport.getInboundFragments().wasRecentlyReceived(messageId);
                if (!messageDup) {
                    // Create new state only if not duplicate recently received
                    // Cap first: a peer spraying distinct message IDs would
                    // otherwise grow this map, and its pooled fragment buffers,
                    // without bound.
                    if (_inboundMessages.size() >= MAX_INBOUND_MESSAGES) {
                        InboundMessageState evicted = evictInboundMessage(_inboundMessages);
                        if (evicted != null) {
                            _context.statManager().addRateData("udp.inboundMessageEvicted", 1);
                            // One line per burst, not per message id: a peer sitting
                            // at the cap is by definition repeating this at packet
                            // rate, and the suppressed count is the fact worth
                            // having, which the suppressor appends to the line.
                            _log.warnThrottled("ssu-inbound-evict",
                                               "Dropping a partial inbound message [" +
                                               _shortHash + "] -> Peer holds " +
                                               MAX_INBOUND_MESSAGES + " at once");
                        }
                    }
                    state = new InboundMessageState(_context, messageId, _remotePeer, data, off, len, frag, isLast);
                    _inboundMessages.put(messageId, state);
                }
            } else {
                messageDup = state.hasFragment(frag);
                if (!messageDup) {
                    boolean fragmentOK = state.receiveFragment(data, off, len, frag, isLast);
                    if (!fragmentOK) {
                        return;
                    }
                    if (state.isComplete()) {
                        messageComplete = true;
                        _inboundMessages.remove(messageId);
                    } else if (state.isExpired()) {
                        messageExpired = true;
                        _inboundMessages.remove(messageId);
                    }
                }
            }
        }

        if (messageDup) {
            messagePartiallyReceived();
            if (frag == 0) {
                _context.statManager().addRateData("udp.ignoreRecentDuplicate", 1);
            }
            synchronized (this) {
                _packetsReceivedDuplicate++;
            }
            if (shouldLogDebug()) {
                if (state != null) {
                    _log.debug("[SSU] Received duplicate fragment -> Ignoring it" +
                            " * Fragment: " + frag + " * State: " + state);
                } else {
                    _log.debug("[SSU] Received duplicate fragment -> Ignoring it" +
                            " * Fragment: " + frag + " * Peer: " + this);
                }
            }
            return;
        }

        if (messageComplete) {
            messageFullyReceived(messageId, state.getCompleteSize());
            if (_transport.getInboundFragments().messageReceived(messageId)) {
                _context.statManager().addRateData("udp.ignoreRecentDuplicate", 1);
                if (shouldLogDebug()) {
                    _log.debug("[SSU] Received duplicate message (MsgID " + messageId + ")" + this);
                }
                return;
            }
            if (shouldLogDebug()) {
                _log.debug("[SSU] Complete message received" + state);
            }
            _context.statManager().addRateData(STAT_RECEIVED_COMPLETE_TIME, state.getLifetime(), state.getLifetime());
            _context.statManager().addRateData(STAT_RECEIVED_COMPLETE_FRAGMENTS, state.getFragmentCount(), state.getLifetime());
            receiveMessage(state);
        } else if (messageExpired) {
            messagePartiallyReceived();
            if (_log.shouldInfo()) {
                _log.info("[SSU] Message expired while only partially received (MsgID " + state.getMessageId() + ')');
            }
            _context.messageHistory().droppedInboundMessage(state.getMessageId(), state.getFrom(),
                "expired while partially read");
            state.releaseResources();
        } else {
            messagePartiallyReceived();
        }
    }

    /**
     * <p>Process a received ACK block.
     */
    public void gotACK(long ackThru, int acks, byte[] ranges) {
        long key = ackKey(ackThru, acks, ranges);
        if (_lastAckKey.getAndSet(key) == key) {
            return;
        }
        try {
            int rangeCount = ranges != null ? ranges.length / 2 : 0;
            SSU2Bitfield ackbf = SSU2Bitfield.fromACKBlock(ackThru, acks, ranges, rangeCount);
            if (shouldLogDebug()) {
                _log.debug("[SSU] Received new ACK block from [" + _shortHash + "] " +
                           SSU2Bitfield.toString(ackThru, acks, ranges, rangeCount));
            }
            try {
                ackbf.forEachAndNot(_ackedMessages, this);
            } finally {
                flushDeferredSeqAcked();
            }
        } catch (Exception e) {
            // Throttled: a confused or spoofed peer repeats this per ACK block, and the
            // bitfield plus the hex dump of the ranges is a dozen lines per occurrence.
            _log.warnThrottled("ssu2-bad-ack-block",
                               badAckRow(ackThru, acks,
                                         ranges != null ? ranges.length / 2 : -1,
                                         e.toString(), peerSegments()));
        }
    }

    /**
     * <p>The row for an ACK block we could not read. The peer is named by its own
     * labels rather than nested inside a {@code Peer:} label, and every number of
     * the block is a segment of its own.
     * <p>Hand-joined the row ran 122 columns on a live router - the peer run is
     * three segments by itself - and the reason the block was rejected, the one
     * part that says what the peer did wrong, fell off the page.
     *
     * @param ackThru the sequence number the block acknowledges through
     * @param acks the entries in the block's single-packet ack bitfield
     * @param rangeCount the ack ranges the block carried, -1 when it carried none
     * @param reason why the block could not be read, the exception's own text
     * @param peer the peer's labelled segments, from {@link #peerSegments()}
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String badAckRow(long ackThru, int acks, int rangeCount, String reason,
                            List<String> peer) {
        List<String> segs = new ArrayList<>(peer);
        segs.add("Through: " + ackThru + " packets");
        segs.add("Acks: " + acks);
        if (rangeCount >= 0)
            segs.add("Ranges: " + rangeCount);
        segs.add("Reason: " + reason);
        return Log.packRow("[SSU] Received Bad ACK block -> Dropping it", segs);
    }


    /**
     * <p>A key identifying one received ACK block, for the duplicate check in
     * {@link #gotACK}. Covers the whole block: the through count, the ACK count
     * and every range byte.
     * <p>The previous key was an int built from the through count, the count and
     * {@link DataHelper#hashCode(byte[])} of the ranges. That helper reads only
     * the first 32 bytes of a longer array, and a range list is longer than that
     * as soon as the peer reports more than 16 ack/nack pairs, so two blocks
     * differing only past byte 31 keyed the same and the second was dropped as a
     * duplicate, leaving the packets only that block acknowledged to be
     * retransmitted. The through count also contributed only its low eight bits.
     * <p>FNV-1a over the bytes, as the check runs on the packet path and must not
     * allocate. A collision costs one extra block processed; a false duplicate
     * costs a retransmit, which is what the check exists to avoid.
     *
     * @param ackThru the packet number the block acknowledges through
     * @param acks the number of packets acknowledged below {@code ackThru}
     * @param ranges the ack/nack range pairs, two bytes per range, null if none
     * @return the key identifying this block
     * @since 0.9.72+
     */
    static long ackKey(long ackThru, int acks, byte[] ranges) {
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < 8; i++) {
            h = (h ^ ((ackThru >>> (i * 8)) & 0xff)) * 0x100000001b3L;
        }
        h = (h ^ (acks & 0xff)) * 0x100000001b3L;
        if (ranges != null) {
            for (byte b : ranges) {
                h = (h ^ (b & 0xff)) * 0x100000001b3L;
            }
        }
        return h;
    }

    /**
     * <p>Process a received Termination block.
     */
    public void gotTermination(int reason, long count) {
        if (shouldLogDebug()) {
            _log.debug("[SSU] Received TERMINATION block -> " +
                       SSU2Util.terminationCodeToString(reason)
                       + "\n* " + this + " * Packets: " + count);
        }
        // Counted for the transport's one tally row a minute - an established
        // session ended by the peer is the same event as one ended during the
        // handshake, and the tally is only the tally if it sees both.
        _transport.getEstablisher().tallyTermination(reason);
        if (reason == SSU2Util.REASON_TERMINATION) { /* ignored */ } // this should only happen at shutdown, where we don't have a post-termination handler
        else if (!_dead) {
            UDPPacket pkt = null;
            try {
                pkt = _transport.getBuilder2().buildSessionDestroyPacket(SSU2Util.REASON_TERMINATION, this);
                _transport.send(pkt);
            } catch (IOException ioe) {
                if (_log.shouldWarn()) {
                    _log.warn("[SSU] Failed to send SessionDestroy -> " + DataHelper.messageOf(ioe));
                }
            }
            _transport.getEstablisher().receiveSessionDestroy(_remoteHostId, this);
            _dead = true;
        }
    }

    /**
     * <p>Process a received PathChallenge block, replying with a PathResponse.
     *
     * @param from source address of the challenge, or null
     * @param data the 8 bytes to echo back
     */
    public void gotPathChallenge(RemoteHostId from, byte[] data) {
        if (shouldLogDebug()) {_log.debug("Received PATH CHALLENGE block, length: " + data.length + " " + this);}
        SSU2Payload.Block block = new SSU2Payload.PathResponseBlock(data);
        UDPPacket pkt = null;
        try {
            pkt = _transport.getBuilder2().buildPacket(Collections.<Fragment>emptyList(),
                                                                 Collections.singletonList(block),
                                                                 this);
            // Answer on the path being probed. A peer starts the probe from the
            // address it wants to move to, and this reply is the proof that the
            // path works - sent to the address we currently use, the peer never
            // sees it and the migration stalls.
            byte[] ip = from != null ? from.getIP() : null;
            if (ip != null) {
                try {
                    DatagramPacket dgram = pkt.getPacket();
                    dgram.setAddress(InetAddress.getByAddress(ip));
                    dgram.setPort(from.getPort());
                } catch (UnknownHostException uhe) {
                    // 4 or 16 bytes always decode; fall back to the current address
                }
            }
            _transport.send(pkt);
            long now = _context.clock().now();
            setLastSendTime(now);
            setLastReceiveTime(now);
        } catch (IOException ioe) { /* build failed */ }
    }

    /**
     * <p>Process a received PathResponse block.
     */
    public void gotPathResponse(RemoteHostId from, byte[] data) {
        if (shouldLogDebug()) {
            _log.debug("Received PATH RESPONSE block, length: " + data.length + " from " + from + ' ' + this);
        }
        // The callback's source address is documented nullable, and every branch
        // below decides by comparing it with a saved one
        if (from == null) {
            if (shouldLogDebug())
                _log.debug("Path response with no source address -> Dropping it");
            return;
        }

        // Set when this path response is the failure that tips the peer over the
        // ban threshold. The session is ended outside the migration lock, so the
        // establisher's teardown cannot be reached through it.
        boolean banned = false;
        // A successful migration hands the peer a token for the new path. Looked
        // up under the lock, built and sent after it - the build allocates a
        // packet number and the send blocks when the endpoint queue is full
        boolean sendToken = false;
        EstablishmentManager.Token token = null;
        synchronized (_migrationLock) {
            switch (_migrationState) {
                case MIGRATION_STATE_PENDING:
                    if (from.equals(_pendingRemoteHostId)) {
                        if (answersPendingChallenge(data, _pathChallengeData, _prevPathChallengeData)) {
                            // Success: update peer address
                            _migrationState = MigrationState.MIGRATION_STATE_NONE;
                            pathVerified();
                            _pathChallengeData = null;
                            _prevPathChallengeData = null;

                            if (shouldLogDebug()) {
                                _log.debug("Connection migration successful, changed address from " + _remoteHostId + " to " + from + ' ' + this);
                            }

                            _transport.changePeerAddress(this, from);
                            // The new path has not been probed, and the write
                            // belongs under the MTU lock, not the migration one
                            resetMTU();

                            // Send NewToken if applicable
                            if (isIPv6() || !_transport.isSymNatted()) {
                                token = _transport.getEstablisher().getInboundToken(from);
                                sendToken = true;
                            } else {
                                messagePartiallyReceived(); // still ACK-eliciting
                            }
                        } else {
                            if (shouldLogDebug()) {
                                // Debug, not warn: the failure re-arms the migration
                                // against every packet the peer sends from the pending
                                // address, so this runs at the peer's packet rate, and
                                // the hex detail is only wanted with the class at DEBUG
                                _log.debug("[SSU] Path response data mismatch. Expected: " + HexDump.dump(_pathChallengeData)
                                        + " Received: " + HexDump.dump(data) + this);
                            } else if (_log.shouldWarn()) {
                                // Throttled: the failure re-arms the migration against
                                // every packet the peer sends from the pending address,
                                // so it runs at the peer's packet rate. One peer produced
                                // 1,960 of these rows a second for 12 minutes.
                                _log.warnThrottled("ssu-path-mismatch",
                                                   Log.packRow("[SSU] Path response rejected -> The reply is not our challenge",
                                                               peerSegments()));
                            }
                            _context.statManager().addRateData(STAT_PATH_RESPONSE_MISMATCH, 1);
                            // Keep the challenge we sent: the reply to it may still be
                            // on its way, and the next attempt usually aims at the
                            // same host id.
                            _prevPathChallengeData = _pathChallengeData;
                            _pathChallengeData = null;
                            _migrationState = MigrationState.MIGRATION_STATE_NONE; // Reset on failure
                            pathVerified();
                            messagePartiallyReceived(); // ACK-eliciting
                            byte[] failIP = from.getIP();
                            if (failIP != null) {
                                banned = _context.banlist().pathFailure(_remotePeer, Addresses.toString(failIP));
                            }
                        }
                    } else if (answersPendingChallenge(data, _pathChallengeData, _prevPathChallengeData)) {
                        // Challenge verified but the source is not the host we
                        // challenged - the same peer answering from a new port (NAT remap)
                        boolean superseded = !DataHelper.eq(data, _pathChallengeData);
                        byte[] newIP = from.getIP();
                        byte[] expectedIP = _pendingRemoteHostId.getIP();
                        if (Arrays.equals(newIP, expectedIP)) {
                            // Same IP, different port - update address
                            if (_log.shouldInfo()) {
                                _log.info(Log.packRow("[SSU] Path response verified -> Updating the peer port" +
                                                      (superseded ?
                                                       " (answers the challenge we replaced)" : ""),
                                                      peerThen("From: " + _pendingRemoteHostId.getPort(),
                                                               "To: " + from.getPort())));
                            }
                            _transport.changePeerAddress(this, from);
                        } else {
                            // Different IP - warn but allow (may be legitimate change)
                            if (_log.shouldWarn()) {
                                _log.warn(pathChangedIpRow(
                                    peerThen("Expected: " + _pendingRemoteHostId,
                                             "Received from: " + from)));
                            }
                            _transport.changePeerAddress(this, from);
                        }
                        _pathChallengeData = null;
                        _prevPathChallengeData = null;
                        _migrationState = MigrationState.MIGRATION_STATE_NONE;
                        pathVerified();
                        messagePartiallyReceived();
                    } else {
                        if (_log.shouldWarn()) {
                            // Throttled per peer: one peer ran this branch 4,954 times
                            // in 12.5 minutes - 6.6 rows a second, 14,862 log lines -
                            // while its replies kept arriving for a challenge we had
                            // already replaced. A global key names one peer of the set
                            // and hides the rest.
                            _log.warnThrottled("ssu-path-no-challenge-" + _remotePeer.toShortBase64(),
                                               pathNoChallengeRow(peerThen("Expected: " + _pendingRemoteHostId,
                                                                          "Received from: " + from)));
                        }
                        // Track port hopping attempts, charged to the address the path response
                        // arrived on - the hosts the peer published in its own RouterInfo prove
                        // nothing about where the packet came from.
                        byte[] hopIP = from.getIP();
                        if (hopIP != null) {
                            String hopStr = Addresses.toString(hopIP);
                            if (!_context.blocklist().isBlocklisted(hopStr)) {
                                _context.banlist().portHopping(_remotePeer, hopStr);
                            }
                        }
                        // The reply answered neither challenge, so keep ours as the
                        // superseded one - the answer to it may arrive next.
                        _prevPathChallengeData = _pathChallengeData;
                        _pathChallengeData = null;
                        _migrationState = MigrationState.MIGRATION_STATE_NONE; // Reset on failure
                        pathVerified();
                        messagePartiallyReceived(); // ACK-eliciting
                    }
                    break;

                default:
                    if (shouldLogDebug()) {
                        _log.debug("[SSU] Received PATH RESPONSE in unexpected migration state: " + _migrationState + this);
                    }
                    messagePartiallyReceived(); // ACK-eliciting
                    break;
            }
        }
        if (sendToken)
            sendNewToken(from, token);
        if (banned) {
            destroyBannedSession();
        }
    }

    /**
     * <p>The peer's own segments followed by the caller's, as one list for
     * {@link Log#packRow(String, List)}.
     * <p>The migration rows all name the peer and then the two addresses the path response
     * was expected from and arrived on. Joining that by hand is what put a labelled peer run
     * behind another label - {@code * Peer: Router: [~nOm4T] * Address: ...} - and left one
     * continuation line 163 columns wide. The packer needs the segments as values to lay them
     * out, so this is where they are collected.
     *
     * @param extra the caller's {@code key: value} segments, in the order the row names them
     * @return the peer's three segments then the caller's, never null
     * @since 0.9.72+
     */
    private List<String> peerThen(String... extra) {
        List<String> rv = new ArrayList<>(3 + extra.length);
        rv.addAll(peerSegments());
        rv.addAll(Arrays.asList(extra));
        return rv;
    }

    /**
     * <p>The row for a path response that verified but arrived from a different IP, where the
     * peer's address is updated anyway.
     * <p>Joined by hand it ran to one continuation line of 163 columns - four times the page -
     * because the peer run was written behind a second label, {@code * Peer: Router: [~nOm4T]
     * * Address: ... * Direction: Inbound}, and every address on the line is 21 characters of
     * IPv6. The packer breaks between segments and never inside an address, so the row keeps
     * its shape at any address length.
     *
     * @param segments the peer's segments then the expected and received addresses
     * @return the row, every emitted line inside the column
     * @since 0.9.72+
     */
    static String pathChangedIpRow(List<String> segments) {
        return Log.packRow("[SSU] Path response from a changed IP -> Updating the peer address",
                           segments);
    }

    /**
     * <p>The row for a path response that answers no challenge this router sent.
     * <p>The same hand-joined shape as {@link #pathChangedIpRow}, and the same fix: the peer
     * run and the two addresses are segments for the packer, not text glued behind a label.
     *
     * @param segments the peer's segments then the expected and received addresses
     * @return the row, every emitted line inside the column
     * @since 0.9.72+
     */
    static String pathNoChallengeRow(List<String> segments) {
        return Log.packRow("[SSU] Path response rejected -> It answers no challenge we sent",
                           segments);
    }

    /**
     * <p>Sends the NewToken block that follows a successful migration, so the peer
     * can establish a second session over the new path. Sent after the migration
     * lock is released - the build allocates a packet number and runs
     * ChaCha20Poly1305, and the send blocks when the endpoint queue is full.
     *
     * @param from the address that answered the challenge
     * @param token the token issued for that address, or null if none was issued
     */
    private void sendNewToken(RemoteHostId from, EstablishmentManager.Token token) {
        SSU2Payload.Block block = new SSU2Payload.NewTokenBlock(token);
        try {
            UDPPacket pkt = _transport.getBuilder2().buildPacket(Collections.<Fragment>emptyList(),
                                                                 Collections.singletonList(block), this);
            _transport.send(pkt);
            long now = _context.clock().now();
            setLastSendTime(now);
            setLastReceiveTime(now);
        } catch (IOException ioe) {
            if (_log.shouldWarn()) {
                _log.warn("[SSU] Failed to send NewToken after successful migration to "
                          + from + " -> " + DataHelper.messageOf(ioe)
                          + "\n* " + toShortString());
            }
        }
    }

    /**
     * <p>End the session of a peer that was just banned for failing path
     * verification. Without this the ban changes nothing about the flood: the
     * peer already holds the session key, so its packets keep decrypting and
     * keep re-arming a migration we keep losing. Destroying the session makes
     * the ban bite - the peer has to establish again, and establishment refuses
     * a banned router.
     *
     * @since 0.9.72+
     */
    private void destroyBannedSession() {
        if (_dead) {return;}
        UDPPacket pkt = null;
        try {
            pkt = _transport.getBuilder2().buildSessionDestroyPacket(SSU2Util.REASON_BANNED, this);
            _transport.send(pkt);
        } catch (IOException ioe) {
            if (_log.shouldWarn()) {
                _log.warn("[SSU] Failed to send SessionDestroy -> " + DataHelper.messageOf(ioe));
            }
        }
        _transport.getEstablisher().receiveSessionDestroy(_remoteHostId, this);
        _dead = true;
    }

    /**
     * <p>Caller should sync; UDPTransport must remove and add to peersByRemoteHost map.
     *
     * @param id the new remote host id, carrying both the address and the port
     * @since 0.9.56
     */
    void changeAddress(RemoteHostId id) {
        _remoteHostId = id;
        _remotePort = id.getPort();
    }

    /**
     * <p>Reassemble a complete multi-fragment message and deliver it inline,
     * without a queue or a receiver pool between the datagram and the router.
     * Will always be more than one fragment.
     *
     * @param state the complete multi-fragment message to reassemble and queue
     */
    private void receiveMessage(InboundMessageState state) {
        int sz = state.getCompleteSize();
        try {
            byte[] buf = new byte[sz];
            int numFragments = state.getFragmentCount();
            ByteArray[] fragments = state.getFragments();
            int off = 0;
            for (int i = 0; i < numFragments; i++) {
                ByteArray ba = fragments[i];
                int len = ba.getValid();
                System.arraycopy(ba.getData(), 0, buf, off, len);
                off += len;
             }
             if (off != sz) {
                 if (_log.shouldWarn()) {
                     _log.warn("[SSU] Fragment reassembly offset mismatch -> Assembled " + off +
                               " of " + sz + " bytes");
                 }
                 return;
             }
             I2NPMessage msg = I2NPMessageImpl.fromRawByteArrayNTCP2(_context, buf, 0, sz, null);
             _transport.messageReceived(msg, null, _remotePeer, state.getLifetime(), sz);
        } catch (I2NPMessageException ime) {
            // Debug, not warn: a peer sending an unparseable I2NP message is
            // remote junk, triggerable per packet. The debug branch called
            // _log.warn(), so enabling debug attached a stack trace to it.
            if (shouldLogDebug()) {
                _log.debug("[SSU] Received an unparseable I2NP message -> Dropping it"
                           + "\n* MsgID: " + state.getMessageId()
                           + "\n* " + toShortString(), ime);
            }
        } catch (RuntimeException e) {
            // e.g. AIOOBE - ours, not the peer's, so the frames are the point.
            if (shouldLogDebug()) {
                _log.debug("[SSU] Handling a received message failed"
                           + "\n* MsgID: " + state.getMessageId()
                           + "\n* " + toShortString(), e);
            } else if (_log.shouldWarn()) {
                _log.warnThrottled("ssu-message-handler",
                                   "[SSU] Handling a received message failed"
                                   + "\n* MsgID: " + state.getMessageId()
                                   + "\n* " + toShortString()
                                   + "\n* Error: " + DataHelper.messageOf(e));
            }
        } finally {state.releaseResources();}
    }

    /**
     * <p>Record the mapping of packet number to what fragments were in it,
     * so we can process acks.
     *
     * @param length including ip/udp header, for logging only
     */
    public void fragmentsSent(long pktNum, int length, List<PacketBuilder2.Fragment> fragments) {
        List<PacketBuilder2.Fragment> tracked =
            _sentMessages.merge(Long.valueOf(pktNum), fragments, PeerState2::mergeFragments);
        if (tracked != fragments) {
            // shouldn't happen
            if (shouldLogDebug()) {
                _log.debug("[SSU] Duplicate data packet -> Packet: " + pktNum +
                           " * Router: " + shortRouterTag());
            }
        } else {
            if (shouldLogDebug()) {
                _log.debug("[SSU] New data packet -> Size: " + length + " bytes * Packet: " + pktNum +
                           " * Fragments: " + fragments.size() + " * Router: " + shortRouterTag());
            }
        }
    }

    /**
     * <p>Combines the fragments already tracked for a packet number with those of
     * a retransmit that reused it. Keeping only the first list would leave the
     * new fragments unACKed and unNACKed - nothing would free them until the
     * message itself expired - so both sets are tracked together. The result is a
     * new list: a reader that has already taken the old one out of the map, an ACK
     * or an expiry sweep, never sees a list it is walking change under it.
     *
     * @param existing the fragments tracked for that packet number
     * @param added the fragments of the retransmit
     * @return both sets in send order, in a list neither caller holds
     * @since 0.9.72+
     */
    static List<PacketBuilder2.Fragment> mergeFragments(List<PacketBuilder2.Fragment> existing,
                                                        List<PacketBuilder2.Fragment> added) {
        List<PacketBuilder2.Fragment> all =
            new ArrayList<PacketBuilder2.Fragment>(existing.size() + added.size());
        all.addAll(existing);
        all.addAll(added);
        return all;
    }

    /**
     * <p>Callback from {@link net.i2p.router.transport.udp.SSU2Bitfield#forEachAndNot}.
     * A new ack was received.
     */
    public void bitSet(long pktNum) {
        if (pktNum == 0 && !_isInbound) {
            // we don't need to save the Session Confirmed for retransmission any more
            synchronized(this) {_sessConfForReTX = null;}
            if (shouldLogDebug()) {_log.debug("[SSU] New ACK of SessionConfirmed " + this);}
            return;
        }
        List<PacketBuilder2.Fragment> fragments = _sentMessages.remove(Long.valueOf(pktNum));
        if (fragments == null) {
            // Not tracked: peer test, relay and path challenge/response packets get a
            // packet number but no entry in _sentMessages, so their ACKs arrive here
            // as unknown and are ignored. Each of those protocols resends on its own
            // timer, so nothing is waiting on the missing route
            if (shouldLogDebug()) {
                _log.debug("[SSU] New ACK of an untracked packet -> Packet: " + pktNum +
                           " * Router: " + shortRouterTag());
            }
            return;
        }
        if (shouldLogDebug()) {
            _log.debug("[SSU] New ACK of packet " + pktNum + " -> Fragments: " + fragments.size() +
                       " * Router: " + shortRouterTag());
        }
        long highest = -1;
        for (PacketBuilder2.Fragment f : fragments) {
            OutboundMessageState state = f.state;
            boolean wasAcked = acked(f);
            if (shouldLogDebug()) {
                if (wasAcked) {_log.debug("[SSU] New ACK of fragment " + f.num + state);}
                // will happen with retransmission as a different packet number
                else {_log.debug("[SSU] Duplicate ACK of fragment " + f.num + state);}
            }
            long sn = state.getSeqNum();
            if (sn > highest) {highest = sn;}
        }
        if (highest > _deferredHighestSeqAcked) {_deferredHighestSeqAcked = highest;}
    }

    /**
     * <p>Highest sequence number acked by the ACK block being processed, for
     * the single batched outbound-queue walk in {@link #flushDeferredSeqAcked}
     * instead of one walk per acked packet number. Calling
     * {@link #highestSeqNumAcked} per callback re-walked the whole send
     * window per bit and counted the same NACKs repeatedly.
     */
    private long _deferredHighestSeqAcked = -1;

    /**
     * <p>Report the ACK block's highest acked sequence number to the outbound
     * queue, once for the block. Call after {@link SSU2Bitfield#forEachAndNot}
     * for each received ACK block.
     */
    private void flushDeferredSeqAcked() {
        long highest = _deferredHighestSeqAcked;
        _deferredHighestSeqAcked = -1;
        if (highest >= 0) {highestSeqNumAcked(highest);}
    }

    /**
     * <p>Note that we just sent the SessionConfirmed packets
     * and save them for retransmission.
     * This is only called the first time.
     * For retransmit see allocateSend() above.
     *
     * @param data the SessionConfirmed packet bodies, retained only if this is
     *             the first send so a retransmission can resend the same bytes
     */
    synchronized void confirmedPacketsSent(byte[][] data) {
        if (_sessConfForReTX == null) {_sessConfForReTX = data;}
        _sessConfSentTime = _context.clock().now();
        _sessConfSentCount++;
    }

    /**
     * <p>The saved SessionConfirmed packets for retransmission.
     *
     * @return null if not sent or already got the ack
     */
    private synchronized UDPPacket[] getRetransmitSessionConfirmedPackets() {
        if (_sessConfForReTX == null) {return null;}
        UDPPacket[] rv = new UDPPacket[_sessConfForReTX.length];
        InetAddress addr = getRemoteIPAddress();
        for (int i = 0; i < rv.length; i++) {
            UDPPacket packet = UDPPacket.acquire(_context, false);
            rv[i] = packet;
            DatagramPacket pkt = packet.getPacket();
            byte[] data = pkt.getData();
            int off = pkt.getOffset();
            System.arraycopy(_sessConfForReTX[i], 0, data, off, _sessConfForReTX[i].length);
            pkt.setLength(_sessConfForReTX[i].length);
            pkt.setAddress(addr);
            pkt.setPort(_remotePort);
            packet.setMessageType(PacketBuilder2.TYPE_CONF);
            packet.setPriority(PacketBuilder2.PRIORITY_HIGH);
        }
        return rv;
    }

    /**
     * <p>Flag byte to be sent in header.
     *
     * @return the header flag byte, {@code 0x01} when the send window has under
     * a third of its capacity left and an immediate ack is requested,
     * otherwise {@code 0}
     * @since 0.9.56, public since 0.9.57 for SSU2Sender interface
     */
    public byte getFlags() {return shouldRequestImmediateAck() ? (byte) 0x01 : 0;}

    /**
     * <p>Whether a SessionDestroy has been sent or received on this session, so the
     * transport can drop the session without a second teardown exchange.
     *
     * @return true once the session has been destroyed
     * @since 0.9.57
     */
    boolean isDead() {return _dead;}

    /**
     * <p>Number of pending sent-but-unacked packet entries.
     *
     * @return the number of packet entries awaiting an ACK, not a byte count
     * @since 0.9.70+
     */
    public int sentMessagesSize() { return _sentMessages.size(); }

    /**
     * <p>Overridden to also clear sent-but-unacked fragments and cancel ACKTimer.
     * Prevents lingering references from keeping orphaned PeerState2 alive.
     */
    @Override
    void dropOutbound() {
        super.dropOutbound();
        _sentMessages.clear();
        _ackTimer.cancel();
    }

    /**
     * <p>A timer to send an ack-only packet.
     */
    private class ACKTimer extends SimpleTimer2.TimedEvent {

        /**
         * <p>Caller must schedule.
         */
        public ACKTimer() {super(_context.simpleTimer2());}

        /**
         * <p>Ack soon, based on the current RTT.
         *
         * @since 0.9.56
         */
        public void schedule() {
            long delta = Math.max(10, Math.min(_rtt/6, getAckFrequency()));
            if (shouldLogDebug()) {
                _log.debug("[SSU] Sending delayed ACK -> Delay: " + delta + "ms * Router: " + shortRouterTag());
            }
            reschedule(delta, true);
        }

        /**
         * <p>Ack almost immediately.
         *
         * @since 0.9.56
         */
        public void scheduleImmediate() {
            _wantACKSendSince = _context.clock().now();
            int rnd = _context.random().nextInt(4) + 2;
            long delta = Math.min(_rtt/16, rnd);
            if (shouldLogDebug()) {
                _log.debug("[SSU] Sending immediate ACK -> Delay: " + delta + "ms * Router: " + shortRouterTag());
            }
            reschedule(delta, true);
        }

        /**
         * <p>Send an ack-only packet, unless acks were already sent
         * as indicated by _wantACKSendSince == 0.
         * Will not requeue unless the acks don't all fit (unlikely).
         */
        public void timeReached() {
            synchronized(PeerState2.this) {
                if (_wantACKSendSince <= 0) {
                    if (shouldLogDebug()) {_log.debug("[SSU] Already ACKed " + PeerState2.this);}
                    return;
                }
                _wantACKSendSince = 0;
            }
            UDPPacket ack = null;
            try {
                ack = _transport.getBuilder2().buildACK(PeerState2.this);
                if (shouldLogDebug()) {_log.debug("[SSU] ACK timer sending ACKs -> Router: " + shortRouterTag());}
                _transport.send(ack);
            } catch (IOException ioe) { /* build failed */ }
        }
    }

}

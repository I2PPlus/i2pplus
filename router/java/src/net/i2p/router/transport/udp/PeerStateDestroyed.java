package net.i2p.router.transport.udp;

import static net.i2p.router.transport.udp.SSU2Util.*;

import com.southernstorm.noise.protocol.CipherState;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.RouterContext;
import net.i2p.util.Addresses;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Small, stub version of PeerState2, for handling destroy acks
 * with possible tokens in them.
 * <p>
 * This is the "closing state" as defined in QUIC RFC-9000 section 10.2.1.
 * Unlike in QUIC, we do increment the packet number for every sent
 * destroy packet. Also, we retain the header and body decryption keys,
 * and we do process any tokens received.
 * We only respond when receiving data or a termination with a non-ack reason.
 * <p>
 * Does not extend PeerState2 or PeerState.
 *
 * @since 0.9.57
 */
class PeerStateDestroyed implements SSU2Payload.PayloadCallback, SSU2Sender {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for the destroyed peer state. */
    private final Log _log;
    /** <p>The SSU transport we serve. */
    private final UDPTransport _transport;
    /** <p>The peer's host id. */
    private final RemoteHostId _remoteHostId;
    /** <p>The MTU for sending to the peer. */
    private final int _mtu;
    /** <p>Connection id we send with. */
    private final long _sendConnID;
    /** <p>Connection id we receive with. */
    private final long _rcvConnID;
    /** <p>Next packet number to send. */
    private final AtomicInteger _packetNumber;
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
    /** <p>Timer scheduling acks and retransmits. */
    private final ACKTimer _ackTimer;
    /** <p>Timer killing this state when it expires. */
    private final KillTimer _killTimer;
    /** <p>When the state was destroyed. */
    private final long _destroyedOn;
    /**
     * <p>Redeclares the base class field: zero means no termination ACK is owed,
     * nonzero is when one first became due.
     */
    protected volatile long _wantACKSendSince;
    /** <p>Reason code for the destroy. */
    private volatile int _destroyReason;
    /**
     * <p>When the kill timer fires, as an absolute time, fixed by the first
     * TERMINATION we get back from the peer. Zero until then.
     */
    private volatile long _killAt;

    /** <p>Maximum lifetime of a destroyed state. */
    private static final long MAX_LIFETIME = 2*60*1000L;
    /** <p>How long after the peer's TERMINATION we remove the state. */
    private static final long KILL_AFTER_TERMINATION = 15*1000L;
    /** <p>Interval between Destroyed packet retransmits. */
    private static final long TERMINATION_RETX_TIME = 7*1000L;

    /**
     * <p>This must be called after the first termination or termination ack
     * was sent from {@link PeerState2}, so the next packet number is correct.
     *
     * @param ctx the router context
     * @param transport the UDP transport
     * @param peer that just sent (or received and sent) a termination
     */
    public PeerStateDestroyed(RouterContext ctx, UDPTransport transport, PeerState2 peer) {
        _context = ctx;
        _transport = transport;
        _log = ctx.logManager().getLog(PeerStateDestroyed.class);
        _remoteHostId = peer.getRemoteHostId();
        _mtu = peer.getMTU();
        _packetNumber = new AtomicInteger((int) peer.getNextPacketNumberNoThrow());
        _sendConnID = peer.getSendConnID();
        _rcvConnID = peer.getRcvConnID();
        _sendCha = peer.getSendCipher();
        _rcvCha = peer.getRcvCipher();
        _sendHeaderEncryptKey1 = peer.getSendHeaderEncryptKey1();
        _rcvHeaderEncryptKey1 = peer.getRcvHeaderEncryptKey1();
        _sendHeaderEncryptKey2 = peer.getSendHeaderEncryptKey2();
        _rcvHeaderEncryptKey2 = peer.getRcvHeaderEncryptKey2();
        _receivedMessages = peer.getReceivedMessages();
        _destroyReason = peer.getDestroyReason();
        _destroyedOn = _context.clock().now();
        _ackTimer = new ACKTimer();
        // if _destroyReason != 1, schedule ack timer to resend termination
        if (_destroyReason != REASON_TERMINATION)
            _ackTimer.schedule(TERMINATION_RETX_TIME);
        _killTimer = new KillTimer();
        _killTimer.schedule(MAX_LIFETIME);
    }

    /**
     * <p>Direct from IES2, there was never a PS2.
     * Caller must send termination after creating.
     *
     * @param ctx the router context
     * @param transport the UDP transport
     * @param id the remote host identifier
     * @param sendID the next outbound session ID
     * @param rcvID the next inbound session ID
     * @param sendCha outbound cipher state
     * @param rcvCha inbound cipher state
     * @param sendKey1 first half of the outbound key
     * @param sendKey2 second half of the outbound key
     * @param rcvKey2 second half of the inbound key
     * @param reason the termination reason code
     */
    public PeerStateDestroyed(RouterContext ctx, UDPTransport transport, RemoteHostId id,
                              long sendID, long rcvID, CipherState sendCha, CipherState rcvCha,
                              byte[] sendKey1, byte[] sendKey2, byte[] rcvKey2,
                              int reason) {
        _context = ctx;
        _transport = transport;
        _log = ctx.logManager().getLog(PeerStateDestroyed.class);
        _remoteHostId = id;
        _mtu = 1280;
        _packetNumber = new AtomicInteger();
        _sendConnID = sendID;
        _rcvConnID = rcvID;
        _sendCha = sendCha;
        _rcvCha = rcvCha;
        _sendHeaderEncryptKey1 = sendKey1;
        _rcvHeaderEncryptKey1 = _transport.getSSU2StaticIntroKey();
        _sendHeaderEncryptKey2 = sendKey2;
        _rcvHeaderEncryptKey2 = rcvKey2;
        _receivedMessages = new SSU2Bitfield(256, 0);
        // ack the Session Confirmed
        _receivedMessages.set(0);
        _destroyReason = reason;
        _destroyedOn = _context.clock().now();
        _ackTimer = new ACKTimer();
        // don't schedule ack timer to resend termination
        _killTimer = new KillTimer();
        _killTimer.schedule(MAX_LIFETIME);
    }

    /**
     * <p>Call at transport shutdown or cache eviction.
     */
    public void kill() {
        _ackTimer.cancel();
        _killTimer.cancel();
        _sendCha.destroy();
        _rcvCha.destroy();
    }


    /**
     * <p>The remote host ID.
     *
     * @return the peer's IP and port as a RemoteHostId
     */
    public RemoteHostId getRemoteHostId() { return _remoteHostId; }
    /**
     * <p>Whether the peer is IPv6.
     *
     * @return whether IPv6
     */
    public boolean isIPv6() { return _remoteHostId.getIP().length == 16; }
    /**
     * <p>The peer's IP address, built from its host id.
     *
     * @return the peer's address
     */
    public InetAddress getRemoteIPAddress() {
        try {
            return InetAddress.getByAddress(_remoteHostId.getIP());
        } catch (UnknownHostException uhe) {
            return null;
        }
    }
    /**
     * <p>The remote port.
     *
     * @return the peer's UDP port
     */
    public int getRemotePort() { return _remoteHostId.getPort(); }
    /**
     * <p>The MTU.
     *
     * @return the maximum UDP payload size in bytes for this peer
     */
    public int getMTU() { return _mtu; }
    /**
     * <p>The next packet number.
     *
     * @return the number for the next outbound packet, then increments
     */
    public long getNextPacketNumber() { return _packetNumber.getAndIncrement(); }
    /**
     * <p>The send connection ID.
     *
     * @return the send conn i d
     */
    public long getSendConnID() { return _sendConnID; }
    /**
     * <p>The send cipher.
     *
     * @return the Noise cipher state for outbound packets
     */
    public CipherState getSendCipher() { return _sendCha; }
    /**
     * <p>The first send header encryption key.
     *
     * @return the send header encrypt key1
     */
    public byte[] getSendHeaderEncryptKey1() { return _sendHeaderEncryptKey1; }
    /**
     * <p>The second send header encryption key.
     *
     * @return the send header encrypt key2
     */
    public byte[] getSendHeaderEncryptKey2() { return _sendHeaderEncryptKey2; }
    /**
     * <p>The destroy reason.
     */
    public void setDestroyReason(int reason) {
        // No-op - intentionally empty
    }
    /**
     * <p>The received messages bitfield.
     *
     * @return the received messages
     */
    public SSU2Bitfield getReceivedMessages() { return _receivedMessages; }
    /**
     * <p>No-op, we don't care what was acked.
     *
     * @return null always, we don't care what was acked
     */
    public SSU2Bitfield getAckedMessages() { return null; }
    /**
     * <p>Track sent fragments; no-op after destruction.
     */
    public void fragmentsSent(long pktNum, int length, List<PacketBuilder2.Fragment> fragments) {
        // No-op - intentionally empty
    }
    /**
     * <p>The flags byte.
     *
     * @return zero, as a destroyed session sends no packets
     */
    public byte getFlags() { return 0; }


    /**
     * <p>The inbound connection ID for this session.
     *
     * @return the connection ID
     */
    long getRcvConnID() { return _rcvConnID; }

    /** <p>Keeps the state alive while a message is partially received. */
    private synchronized void messagePartiallyReceived() {
        if (_wantACKSendSince <= 0) {
            long now = _context.clock().now();
            if (_destroyedOn - now < MAX_LIFETIME) {
                _wantACKSendSince = now;
                _ackTimer.schedule();
            }
        }
    }

    /**
     * <p>Handle one packet received from the peer.
     *
     * @param packet fully encrypted, header and body decryption will be done here
     */
    void receivePacket(UDPPacket packet) {
        receivePacket(packet.getRemoteHost(), packet);
    }

    /**
     * <p>Handle one packet received from the given source address.
     *
     * @param from the address the packet was received from
     * @param packet fully encrypted, header and body decryption will be done here
     * @since 0.9.55
     */
    void receivePacket(RemoteHostId from, UDPPacket packet) {
        if (!from.equals(_remoteHostId)) {
            // One line per burst, not per packet: a peer whose state was already
            // destroyed keeps sending until its own timeout, so this used to run
            // at packet rate. No shouldWarn() guard - the suppressor has to see
            // every occurrence for its collapsed count to be right. The address
            // is in the message, the key is fixed.
            _log.warnThrottled("ssu2-host-id-mismatch",
                               "Dropping irregular packet from " + from +
                               " -> Host/packet ID mismatch");
        }
        DatagramPacket dpacket = packet.getPacket();
        byte[] data = dpacket.getData();
        int off = dpacket.getOffset();
        int len = dpacket.getLength();
        try {
            SSU2Header.Header header = SSU2Header.trialDecryptShortHeader(packet, _rcvHeaderEncryptKey1, _rcvHeaderEncryptKey2);
            if (header == null) {
                // One row per burst, not per packet: a peer that has not noticed this state is
                // gone keeps sending, so this row ran at packet rate. No shouldWarn() guard - the
                // suppressor has to see every occurrence for its collapsed count to be right.
                _log.warnThrottled("ssu2-destroyed-short-packet",
                                   shortPacketRow(len, _remoteHostId.toString()));
                return;
            }
            if (header.getDestConnID() != _rcvConnID) {
                if (_log.shouldWarn()) {
                    _log.warn(wrongConnIdRow(len, _remoteHostId.toString(), destroyedAgo(),
                                             header));
                }
                return;
            }
            if (header.getType() != DATA_FLAG_BYTE) {
                // for direct from IES2, these could be retransmitted session confirmed
                if (_log.shouldDebug()) {
                    _log.debug(notDataRow(len, _remoteHostId.toString(),
                                          SSU2Util.headerTypeLabel(header.getType())));
                }
                // Track bad packets for repeat offender detection (skip if already blocklisted).
                // Charge the strike to the address the packet arrived on - the hosts in the
                // peer's own RouterInfo are the peer's to write, so banning one of them lets a
                // peer get a stranger's address blocked while its own stays clean. The peer
                // hash goes along for the BanLogger's caps and version; a packet with no
                // observed address strikes nobody.
                byte[] badIP = _remoteHostId.getIP();
                if (badIP != null) {
                    String ipStr = Addresses.toString(badIP);
                    if (!_context.blocklist().isBlocklisted(ipStr)) {
                        Hash peerHash = _remoteHostId.getPeerHash();
                        if (peerHash != null) {
                            _context.banlist().badPacket(peerHash, null, ipStr);
                        } else {
                            _context.banlist().badPacket(ipStr, null);
                        }
                    }
                }
                return;
            }
            long n = header.getPacketNumber();
            SSU2Header.acceptTrialDecrypt(packet, header);
            synchronized (_rcvCha) {
                _rcvCha.setNonce(n);
                _rcvCha.decryptWithAd(header.data, data, off + SHORT_HEADER_SIZE, data, off + SHORT_HEADER_SIZE, len - SHORT_HEADER_SIZE);
            }

            // We do not call set() so we won't ack anything else received
            // We do not call get() or do a dup check at all, because
            // spec says a packet with termination may be retransmitted as-is
            // and we need to respond to it
            //    return;

            int payloadLen = len - (SHORT_HEADER_SIZE + MAC_LEN);
            if (_log.shouldDebug())
                _log.debug("Received a new " + len + " byte packet -> Packet number: " + n +
                             " * From: " + this);
            SSU2Payload.processPayload(_context, this, data, off + SHORT_HEADER_SIZE, payloadLen, false, from);
        } catch (Exception e) {
            // Debug, not warn: an unparseable packet from a peer we have already
            // destroyed the state for is remote junk, triggerable per packet.
            if (_log.shouldDebug())
                _log.debug("Unparseable packet from " + this + " -> Dropping it, " + DataHelper.messageOf(e));
        }
    }


    /**
     * <p>Process a received DateTime block; no-op after destruction.
     */
    public void gotDateTime(long time) {
        // No-op - intentionally empty
    }
    /**
     * <p>Process a received Options block; no-op after destruction.
     */
    public void gotOptions(byte[] options, boolean isHandshake) {
        // No-op - intentionally empty
    }

    /**
     * <p>Process a received RouterInfo block.
     */
    public void gotRI(RouterInfo ri, boolean isHandshake, boolean flood) {
        if (_log.shouldDebug())
            _log.debug("Received RouterInfo block from " + this);
        messagePartiallyReceived();
    }

    /**
     * <p>Process a received RouterInfo fragment block.
     */
    public void gotRIFragment(byte[] data, boolean isHandshake, boolean flood, boolean isGzipped, int frag, int totalFrags) {
        if (_log.shouldDebug())
            _log.debug("Received RouterInfo FRAGMENT block from " + this);
        messagePartiallyReceived();
    }

    /**
     * <p>Process a received Address block; no-op after destruction.
     */
    public void gotAddress(byte[] ip, int port) {
        // No-op - intentionally empty
    }
    /**
     * <p>Process a received RelayTagRequest block; no-op after destruction.
     */
    public void gotRelayTagRequest() {
        // No-op - intentionally empty
    }
    /**
     * <p>Process a received RelayTag block; no-op after destruction.
     */
    public void gotRelayTag(long tag) {
        // No-op - intentionally empty
    }

    /**
     * <p>Process a received RelayRequest block.
     */
    public void gotRelayRequest(byte[] data) {
        if (_log.shouldDebug())
            _log.debug("Received RELAY block from " + this);
        messagePartiallyReceived();
    }

    /**
     * <p>Process a received RelayResponse block.
     */
    public void gotRelayResponse(int status, byte[] data) {
        if (_log.shouldDebug())
            _log.debug("Received RELAY block from " + this);
        messagePartiallyReceived();
    }

    /**
     * <p>Process a received RelayIntro block.
     */
    public void gotRelayIntro(Hash aliceHash, byte[] data) {
        if (_log.shouldDebug())
            _log.debug("Received RELAY block from " + this);
        messagePartiallyReceived();
    }

    /**
     * <p>Process a received PeerTest block.
     */
    public void gotPeerTest(int msg, int status, Hash h, byte[] data) {
        if (_log.shouldDebug())
            _log.debug("Received PEER TEST block from " + this);
        messagePartiallyReceived();
    }

    /**
     * <p>Process a received Token block.
     */
    public void gotToken(long token, long expires) {
        if (_log.shouldDebug())
            _log.debug("Received TOKEN: " + token + " expires " + DataHelper.formatTime(expires) + " from " + this);
        _transport.getEstablisher().addOutboundToken(_remoteHostId, token, expires);
        // do NOT send an ACK for this, as it is likely to be in with the termination ack.
        // gotTermination() will request ack if necessary
    }

    /**
     * <p>Process a received I2NP block.
     */
    public void gotI2NP(I2NPMessage msg) {
        if (_log.shouldDebug())
            _log.debug("Received I2NP block: " + msg + " from " + this);
        messagePartiallyReceived();
    }

    /**
     * <p>Process a received Fragment block.
     */
    public void gotFragment(byte[] data, int off, int len, long messageId, int frag, boolean isLast) {
        if (_log.shouldDebug())
            _log.debug("Received FRAGMENT block from " + this);
        messagePartiallyReceived();
    }

    /**
     * <p>Process a received ACK block; no-op after destruction.
     */
    public void gotACK(long ackThru, int acks, byte[] ranges) {
        // No-op - intentionally empty
    }

    /**
     * <p>Process a received Termination block.
     */
    public void gotTermination(int reason, long count) {
        if (_log.shouldInfo()) {
            _log.info("Received TERMINATION block -> " + SSU2Util.terminationCodeToString(reason)
                      + " * " + this
                      + " * Our reason: " + SSU2Util.terminationCodeToString(_destroyReason));
        }
        if (reason == SSU2Util.REASON_TERMINATION) {
            long now = _context.clock().now();
            // prevent any additional tranmissions if other packets come in
            // i2pd has a bug and may send I2NP after termination ack
            _wantACKSendSince = now + 9999999;
            // cancel termination retx, fire kill timer sooner. The deadline is
            // fixed by the first reply: receivePacket deliberately does no
            // duplicate check, so a peer that replays TERMINATION must not be
            // able to keep pushing the removal out
            _killAt = killDeadline(_killAt, now);
            _ackTimer.cancel();
            _killTimer.reschedule(Math.max(0, _killAt - now));

        } else {
            // If we received a destroy besides reason_termination, send reason_termination
            // Note that i2pd before 0.9.57 has a bug and will send a second termination in response to our first ack
            _destroyReason = SSU2Util.REASON_TERMINATION;
            messagePartiallyReceived();
        }
    }

    /**
     * <p>When a destroyed state is removed after the peer's TERMINATION reply.
     * The first reply fixes the deadline at one window from then; a replay keeps
     * that deadline rather than starting a new one, so the wait cannot be pushed
     * out without bound by a peer that keeps repeating itself.
     *
     * @param killAt the deadline from an earlier reply, {@code 0} if this is the first
     * @param now the current time in ms
     * @return the absolute time to remove the state, in ms since the epoch
     * @since 0.9.72+
     */
    static long killDeadline(long killAt, long now) {
        return killAt > 0 ? killAt : now + KILL_AFTER_TERMINATION;
    }

    /**
     * <p>Process a received PathChallenge block; no-op after destruction.
     */
    public void gotPathChallenge(RemoteHostId from, byte[] data) {
        // No-op - intentionally empty
    }
    /**
     * <p>Process a received PathResponse block; no-op after destruction.
     */
    public void gotPathResponse(RemoteHostId from, byte[] data) {
        // No-op - intentionally empty
    }


    /**
     * <p>A timer to send an ack+destroy packet.
     */
    private class ACKTimer extends SimpleTimer2.TimedEvent {
        /** <p>Delay before the next Destroyed retransmit. */
        private long _delay = TERMINATION_RETX_TIME;

        /**
         * <p>Caller must schedule.
         */
        public ACKTimer() {
            super(_context.simpleTimer2());
        }

        /**
         * <p>Schedule the ack+destroy packet.
         */
        public void schedule() {
            // delay to implement a simple rate limit, as recommended by QUIC
            reschedule(250, true);
        }

        /**
         * <p>Send a termination+ack+token packet, unless acks were already sent
         * as indicated by _wantACKSendSince == 0.
         * Also does retransmission, if we were the one that sent the first termination.
         */
        public void timeReached() {
            synchronized(PeerStateDestroyed.this) {
                if (_wantACKSendSince <= 0 && _destroyReason == REASON_TERMINATION)
                    return;
                _wantACKSendSince = 0;
            }
            // If we received a destroy, send reason_termination
            // otherwise, send the original reason.

            try {
                UDPPacket pkt = _transport.getBuilder2().buildSessionDestroyPacket(_destroyReason, PeerStateDestroyed.this);
                if (_log.shouldDebug())
                    _log.debug("Sending TERMINATION reason " + _destroyReason + " to " + PeerStateDestroyed.this);
                _transport.send(pkt);
            } catch (IOException ioe) { /* ignored */ }
            if (_destroyReason != REASON_TERMINATION) {
                _delay *= 2;
                reschedule(_delay);
            }
        }
    }

    /**
     * <p>A timer to remove us from the transport list.
     */
    private class KillTimer extends SimpleTimer2.TimedEvent {

        /**
         * <p>Caller must schedule.
         */
        public KillTimer() {
            super(_context.simpleTimer2());
        }

        /**
         * <p>Remove this peer from the transport list.
         */
        public void timeReached() {
            _ackTimer.cancel();
            _transport.removeRecentlyClosed(PeerStateDestroyed.this);
            _sendCha.destroy();
            _rcvCha.destroy();
        }
    }

    /**
     * <p>String representation of this destroyed peer.
     */
    @Override
    public String toString() {
        return _remoteHostId + " (destroyed " + DataHelper.formatDuration(_context.clock().now() - _destroyedOn) + " ago)";
    }

    /**
     * <p>How long ago this state was destroyed, in the words a row prints.
     *
     * @return the age in words, never null
     * @since 0.9.72+
     */
    private String destroyedAgo() {
        return DataHelper.formatDuration(_context.clock().now() - _destroyedOn);
    }

    /**
     * <p>The row for a packet whose short header could not be decrypted at all.
     * <p>This ran unthrottled at packet rate, and wrote the size and the source as two
     * parentheticals glued onto the sentence - {@code (40 bytes) from 1.2.3.4:5678 (destroyed 5m
     * ago)} - which is the form the log page reads as noise, and the second of them is a value
     * appended to a value.
     *
     * @param size bytes in the packet
     * @param address the source address, as the peer is reached on it
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String shortPacketRow(int size, String address) {
        return "Packet too short -> Ignored on a destroyed peer * Address: " + address +
               " * Size: " + size + " bytes";
    }

    /**
     * <p>The row for a packet that arrived for a connection id this state does not have.
     * <p>The source and the age of the destroyed state each get a key of their own - the age used
     * to be a parenthetical appended to the address, so the two read as one value.
     *
     * @param size bytes in the packet
     * @param address the source address, as the peer is reached on it
     * @param destroyed how long ago this state was destroyed, in words
     * @param header the header that was decrypted, printed on its own two lines
     * @return the row, on three lines plus the header's own, never null
     * @since 0.9.72+
     */
    static String wrongConnIdRow(int size, String address, String destroyed,
                                 SSU2Header.Header header) {
        return "Wrong destination connection ID -> Ignored on a destroyed peer" +
               " * Address: " + address +
               "\n* Size: " + size + " bytes * Destroyed: " + destroyed + " ago" +
               "\n* Packet header: " + header;
    }

    /**
     * <p>The row for a packet that is not a data packet, on a state that is already destroyed.
     *
     * @param size bytes in the packet
     * @param address the source address, as the peer is reached on it
     * @param type the header type, in words
     * @return the row, on two lines, never null
     * @since 0.9.72+
     */
    static String notDataRow(int size, String address, String type) {
        return "Packet is not a data packet -> Ignored on a destroyed peer * Address: " + address +
               "\n* Type: " + type + " * Size: " + size + " bytes";
    }
}

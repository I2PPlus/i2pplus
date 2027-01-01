package net.i2p.router.transport.udp;

import static net.i2p.router.transport.udp.SSU2Util.*;

import com.southernstorm.noise.protocol.ChaChaPolyCipherState;
import com.southernstorm.noise.protocol.HandshakeState;
import com.southernstorm.noise.protocol.NoiseInit;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.i2p.crypto.HKDF;
import net.i2p.crypto.EncType;
import net.i2p.crypto.KeyFactory;
import net.i2p.data.Base64;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.BanLogger;
import net.i2p.router.networkdb.kademlia.FloodfillNetworkDatabaseFacade;
import net.i2p.router.transport.TransportImpl;
import net.i2p.util.Addresses;
import net.i2p.util.Log;
import net.i2p.util.VersionComparator;

/**
 * <p>Data for a new connection being established, where the remote peer has
 * initiated the connection with us.  In other words, they are Alice and
 * we are Bob.
 * <p>
 * SSU2 only.
 *
 * @since 0.9.54
 */
class InboundEstablishState2 extends InboundEstablishState implements SSU2Payload.PayloadCallback {
    /** <p>Records why routers were banned. */
    private final BanLogger _banLogger;
    /** <p>The SSU transport we serve. */
    private final UDPTransport _transport;
    /** <p>Alice's socket address. */
    private final InetSocketAddress _aliceSocketAddress;
    /** <p>Connection id we receive with. */
    private final long _rcvConnID;
    /** <p>Connection id we send with. */
    private final long _sendConnID;
    /** <p>The handshake token echoed to Alice. */
    private final long _token;
    /** <p>Handshake state for the ratchet keys. */
    private final HandshakeState _handshakeState;
    /** <p>Version of the handshake. */
    private final int _version;
    /** <p>First header encryption key for sending. */
    private byte[] _sendHeaderEncryptKey1;
    /** <p>Second header encryption key for sending. */
    private byte[] _sendHeaderEncryptKey2;
    /** <p>Second header encryption key for receiving. */
    private byte[] _rcvHeaderEncryptKey2;
    /** <p>Session Created packet held for retransmission. */
    private byte[] _sessCrForReTX;
    /** <p>Session Confirmed fragments for retransmission. */
    private byte[][] _sessConfFragments;
    /** <p>When the handshake started. */
    private long _timeReceived;
    /** <p>Our clock skew to Alice, in ms. */
    private long _skew; // not adjusted for RTT
    /** <p>The MTU agreed for the new peer. */
    private int _mtu;
    /** <p>The peer state being built, once created. */
    private PeerState2 _pstate;
    /** <p>Data packets queued before the handshake finished. */
    private List<UDPPacket> _queuedDataPackets;
    /** <p>True to enforce the handshake token. */
    private static final boolean ENFORCE_TOKEN = true; // testing
    /** <p>Maximum clock skew accepted in a handshake. */
    private static final long MAX_SKEW = 2*60*1000L;
    /** <p>First version supporting SSU2 relays. */
    private static final String MIN_RELAY_VERSION = "0.9.57"; // SSU2 fixes (2.1.0)

    /**
     * <p>Start a new handshake with the given incoming packet,
     * which must be a Session Request or Token Request.
     * <p>
     * Caller must then check getState() and build a
     * Retry or Session Created in response.
     *
     * @param ctx the router context
     * @param transport the UDP transport this inbound handshake belongs to
     * @param packet with all header encryption removed,
     *               either a SessionRequest OR a TokenRequest.
     * @throws GeneralSecurityException if the connection IDs in the packet are identical
     */
    public InboundEstablishState2(RouterContext ctx, UDPTransport transport,
                                  UDPPacket packet) throws GeneralSecurityException {
        super(ctx, (InetSocketAddress) packet.getPacket().getSocketAddress());
        _transport = transport;
        _banLogger = BanLogger.get(ctx);
        DatagramPacket pkt = packet.getPacket();
        _aliceSocketAddress = (InetSocketAddress) pkt.getSocketAddress();
        byte[] introKey = transport.getSSU2StaticIntroKey();
        _sendHeaderEncryptKey1 = introKey;
        //_sendHeaderEncryptKey2 set below
        //_rcvHeaderEncryptKey2 set below
        int off = pkt.getOffset();
        int len = pkt.getLength();
        byte[] data = pkt.getData();
        _rcvConnID = DataHelper.fromLong8(data, off);
        _sendConnID = DataHelper.fromLong8(data, off + SRC_CONN_ID_OFFSET);
        if (_rcvConnID == _sendConnID) {throw new GeneralSecurityException("Identical Connection IDs");}
        int type = data[off + TYPE_OFFSET] & 0xff;
        long token = DataHelper.fromLong8(data, off + TOKEN_OFFSET);
        _version = data[off + VERSION_OFFSET] & 0xff;
        NoiseInit.PatternID pattern;
        KeyFactory hkf;
        int overhead = LONG_HEADER_SIZE + KEY_LEN + MAC_LEN;
        boolean isIPv6 = _aliceIP.length == 16;
        switch (_version) {
            case 2:
                pattern = NoiseInit.PatternID.XK_SSU2;
                _handshakeState = new HandshakeState(pattern, HandshakeState.RESPONDER, transport.getXDHFactory());
                break;
            case 3:
                if (type == SESSION_REQUEST_FLAG_BYTE) {
                    int ipOverhead = (isIPv6 ? PacketBuilder2.IPV6_HEADER_SIZE : PacketBuilder2.IP_HEADER_SIZE) + PacketBuilder2.UDP_HEADER_SIZE;
                    _mtu = Math.max(PeerState2.MIN_MTU, len + ipOverhead);
                }
                pattern = NoiseInit.PatternID.XKHFS_512_SSU2;
                overhead += pqRequestExtra(_version);
                hkf = _context.eciesEngine().getHybridKeyFactory(EncType.MLKEM512_X25519);
                _handshakeState = new HandshakeState(pattern, HandshakeState.RESPONDER, transport.getXDHFactory(), hkf);
                break;
            case 4:
                int ourmtu = transport.getSSU2MTU(isIPv6);
                int min = isIPv6 ? PeerState2.MIN_MLKEM768_IPV6_MTU : PeerState2.MIN_MLKEM768_IPV4_MTU;
                if (ourmtu > 0 && ourmtu < min) {
                    _currentState = InboundState.IB_STATE_FAILED;
                    UDPPacket retry = transport.getBuilder2().buildRetryPacket(this, SSU2Util.REASON_VERSION);
                    transport.send(retry);
                    throw new GeneralSecurityException("Our MTU too small for version 4 (retry sent): " + ourmtu);
                }
                if (type == SESSION_REQUEST_FLAG_BYTE) {
                    int ipOverhead = (isIPv6 ? PacketBuilder2.IPV6_HEADER_SIZE : PacketBuilder2.IP_HEADER_SIZE) + PacketBuilder2.UDP_HEADER_SIZE;
                    _mtu = Math.max(min, len + ipOverhead);
                }
                pattern = NoiseInit.PatternID.XKHFS_768_SSU2;
                overhead += pqRequestExtra(_version);
                hkf = _context.eciesEngine().getHybridKeyFactory(EncType.MLKEM768_X25519);
                _handshakeState = new HandshakeState(pattern, HandshakeState.RESPONDER, transport.getXDHFactory(), hkf);
                break;
            default:
                throw new GeneralSecurityException("Bad version " + _version +
                                                   " in session/token request from " +
                                                   Addresses.toString(_aliceSocketAddress.getAddress().getAddress()) + ':' +
                                                   _aliceSocketAddress.getPort());
        }
        _handshakeState.getLocalKeyPair().setKeys(transport.getSSU2StaticPrivKey(), 0,
                                                   transport.getSSU2StaticPubKey(), 0);
        String aliceIP = _aliceSocketAddress.getAddress().getHostAddress();
        if (type == TOKEN_REQUEST_FLAG_BYTE) {
            if (_log.shouldDebug()) {_log.debug("[SSU] Received Token Request from: " + aliceIP);}
            _currentState = InboundState.IB_STATE_TOKEN_REQUEST_RECEIVED;
            // decrypt in-place
            ChaChaPolyCipherState chacha = new ChaChaPolyCipherState();
            chacha.initializeKey(introKey, 0);
            long n = DataHelper.fromLong(data, off + PKT_NUM_OFFSET, 4);
            chacha.setNonce(n);
            chacha.decryptWithAd(data, off, LONG_HEADER_SIZE,
                                 data, off + LONG_HEADER_SIZE, data, off + LONG_HEADER_SIZE, len - LONG_HEADER_SIZE);
            chacha.destroy();
            processPayload(data, off + LONG_HEADER_SIZE, len - (LONG_HEADER_SIZE + MAC_LEN), true);
            _sendHeaderEncryptKey2 = introKey;
            do {token = ctx.random().nextLong();}
            while (token == 0);
            _token = token;
        } else if (type == SESSION_REQUEST_FLAG_BYTE && (token == 0 ||
                    (ENFORCE_TOKEN && !_transport.getEstablisher().isInboundTokenValid(_remoteHostId, token)))) {
            // i2pd thru 0.9.55 ignores zero token + termination in retry
            if (_log.shouldInfo()) {
                _log.info("[SSU] Invalid token in Session Request -> Rejecting it" +
                          " * Token: " + token + " * From: " + aliceIP);
            }
            if (token == 0) {
                throw new GeneralSecurityException("Zero token in Session Request from: " + aliceIP);
            }
            _currentState = InboundState.IB_STATE_REQUEST_BAD_TOKEN_RECEIVED;
            _sendHeaderEncryptKey2 = introKey;
            // Generate token for the retry.
            // We do NOT register it with the EstablishmentManager, it must be used immediately.
            do {token = ctx.random().nextLong();}
            while (token == 0);
            _token = token;
            // do NOT bother to init the handshake state and decrypt the payload
            _timeReceived = _establishBegin;
        } else {
            // fast MSB check for key < 2^255
            if ((data[off + LONG_HEADER_SIZE + KEY_LEN - 1] & 0x80) != 0) {
                throw new GeneralSecurityException(" BAD PK message #1");
            }
            // probably don't need again
            _token = token;
            _handshakeState.start();
            if (_version != 2)
                _handshakeState.mixHash(_context.routerHash().getData(), 0, 32);
            _handshakeState.mixHash(data, off, LONG_HEADER_SIZE);

            // decrypt in-place
            try {
                _handshakeState.readMessage(data, off + LONG_HEADER_SIZE, len - LONG_HEADER_SIZE, data, off + LONG_HEADER_SIZE);
            } catch (GeneralSecurityException gse) {
                if (_log.shouldDebug()) {
                    _log.debug("[SSU] Session Request error -> State at failure: " + _handshakeState +
                               '\n' + net.i2p.util.HexDump.dump(data, off, len), gse);
                }
                throw gse;
            }
            processPayload(data, off + LONG_HEADER_SIZE, len - overhead, true);
            _sendHeaderEncryptKey2 = SSU2Util.hkdf(_context, _handshakeState.getChainingKey(), "SessCreateHeader");
            _currentState = InboundState.IB_STATE_REQUEST_RECEIVED;
        }
        if (_currentState == InboundState.IB_STATE_FAILED) {
            // termination block received
            throw new GeneralSecurityException("Termination block in Session/Token Request");
        }
        if (_timeReceived == 0) {
            _currentState = InboundState.IB_STATE_FAILED;
            throw new GeneralSecurityException("No DateTime block in Session/Token Request");
        }
        _skew = _establishBegin - _timeReceived;
        if (_skew > MAX_SKEW || _skew < 0 - MAX_SKEW) {
            _currentState = InboundState.IB_STATE_FAILED;
            // send retry with termination
            UDPPacket retry = _transport.getBuilder2().buildRetryPacket(this, SSU2Util.REASON_SKEW);
            _transport.send(retry);
            throw new GeneralSecurityException("Max skew of 2m exceeded (" + _skew + "ms) in Session/Token Request (Retry sent)");
        }
        packetReceived();
        if (_log.shouldDebug()) {_log.debug("[SSU] New request type " + type + " len " + len + " on " + this);}
    }

    /**
     * <p>Report the SSU 2 version negotiated with the peer.
     *
     * @return the negotiated protocol version number
     * @since 0.9.54
     */
    public int getVersion() {return _version;}

    /**
     * <p>The MTU to use for packets to this peer: his MTU, as learned from his
     * address options or from the size of the request he sent, capped by our
     * own when we know it. The version 4 handshake needs an MTU of
     * {@link PeerState2#MIN_MLKEM768_IPV4_MTU} or
     * {@link PeerState2#MIN_MLKEM768_IPV6_MTU}, and the padding in a session
     * created is sized from this.
     *
     * @return the MTU in bytes, 0 if unknown
     */
    public int getMTU() {
        boolean ipv6 = _aliceIP.length == 16;
        int ourmtu = _transport.getSSU2MTU(ipv6);
        return ourmtu > 0 ? Math.min(_mtu, ourmtu) : _mtu;
    }

    /**
     * <p>Processes one handshake payload.
     *
     * @param payload the packet payload
     * @param offset where the handshake data starts
     * @param length the handshake data length
     * @param isHandshake true for a handshake packet
     * @throws GeneralSecurityException if the decryption or MAC fails
     */
    private void processPayload(byte[] payload, int offset, int length, boolean isHandshake) throws GeneralSecurityException {
        try {
            int blocks = SSU2Payload.processPayload(_context, this, payload, offset, length, isHandshake, null);
            if (_log.shouldDebug()) {_log.debug("[SSU] Processed " + blocks + " blocks on " + this);}
        } catch (RIException rie) {
            // One row for the rejection. The detail message already names the
            // failure and carries the reason code, and a stack trace of a
            // peer-driven rejection tells the reader nothing the row does not -
            // a hostile peer decides how often we get here.
            if (_log.shouldInfo())
                _log.info("[SSU] Inbound handshake rejected -> " + DataHelper.messageOf(rie) + " * " + toShortString());
            int reason = rie.getReason();
            PeerStateDestroyed psd = createPeerStateDestroyed(reason);
            _transport.addRecentlyClosed(psd);
            try {
                UDPPacket pkt = _transport.getBuilder2().buildSessionDestroyPacket(reason, psd);
                _transport.send(pkt);
                if (_log.shouldInfo())
                    _log.info("[SSU] Sent TERMINATION -> " + SSU2Util.terminationCodeToString(reason) +
                              " (Reason: " + reason + ')');
            } catch (IOException ioe) { /* ignored */ }
            throw new GeneralSecurityException("IES2 Payload Error", rie);
        } catch (DataFormatException dfe) {
            // No in-session response is possible, so this row is all the peer gets.
            if (_log.shouldInfo())
                _log.info("[SSU] Inbound handshake rejected -> " + DataHelper.messageOf(dfe) + " * " + toShortString());
            throw new GeneralSecurityException("IES2 Payload Error", dfe);
        } catch (Exception e) {
            // Not a peer-driven rejection - ours, so the trace stays with the row.
            if (_log.shouldInfo())
                _log.info("[SSU] Inbound handshake failed -> " + e.getClass().getSimpleName() + ": " +
                          DataHelper.messageOf(e) + " * " + toShortString(), e);
            throw new GeneralSecurityException("IES2 Payload Error", e);
        }
    }

    /**
     * <p>Payload callback: got a DateTime block.
     */
    @Override
    public void gotDateTime(long time) {
        _timeReceived = time;
    }

    /**
     * <p>Got an Options block.
     */
    public void gotOptions(byte[] options, boolean isHandshake) {
        if (_log.shouldDebug()) {_log.debug("[SSU] Received OPTIONS block");}
    }

    /**
     * <p>For most errors here we throw a RIException with a reason code,
     * which is caught in {@link #processPayload} to create a PeerStateDestroyed
     * and send a termination with that reason.
     * <p>
     * Plain DataFormatExceptions indicate you may not respond in-session.
     */
    public void gotRI(RouterInfo ri, boolean isHandshake, boolean flood) throws DataFormatException {
        if (isHandshake) {throw new DataFormatException("RouterInfo in Session Request");}
        if (_receivedUnconfirmedIdentity != null) {throw new DataFormatException("Duplicate RouterInfo in SessionConfirmed");}
        _receivedUnconfirmedIdentity = ri.getIdentity();
        if (ri.getPublished() < 0) {
            // The payload parser marks an RI with published = -1 only after it
            // has verified the signature over the wire bytes, so the identity is
            // as trustworthy as a parsed RI's. This is also the only place the
            // session can be dropped for it: a recovered RI carries no address,
            // so the address selection below would fail first and lose the ban.
            Hash h = _receivedUnconfirmedIdentity.calculateHash();
            boolean isBanned = _context.banlist().isBanlisted(h);
            throw rejectPublicationDate(ri, h, Addresses.toString(_aliceIP, _alicePort), isBanned, true);
        }

        // try to find the right address, because we need the MTU
        boolean isIPv6 = _aliceIP.length == 16;
        AddressSelection sel = selectSessionAddress(_transport.getTargetAddresses(ri), isIPv6, _aliceIP);
        RouterAddress ra = sel.ra;
        String mismatchMessage = sel.mismatchMessage;
        if (ra == null) {
            // The finding is which family has no address on this RouterInfo. The
            // dump that used to follow spent the 80 characters the reason is
            // allowed, and the peer is already named by hash on the same row.
            throw new AddressFamilyFault("No SSU2 address for the " +
                                         (isIPv6 ? "IPv6" : "IPv4") + " family we connected over");
        }
        byte[] nb = new byte[KEY_LEN];
        // compare to the _handshakeState
        _handshakeState.getRemotePublicKey().getPublicKey(nb, 0);
        _sendHeaderEncryptKey1 = parseSessionKeys(ra, nb);

        // only after here can we throw RIExceptions and send a response in-session
        // because we have his ikey and we verified he's the owner of the RI
        Hash h = _receivedUnconfirmedIdentity.calculateHash();
        validateRouterInfo(ri, ra, mismatchMessage);

        _mtu = parseMTU(ra);

        try {
            RouterInfo old = _context.netDb().store(h, ri);
            if (flood && !ri.equals(old)) {
                FloodfillNetworkDatabaseFacade fndf = (FloodfillNetworkDatabaseFacade) _context.netDb();
                if (fndf.floodConditional(ri)) {
                    if (_log.shouldDebug()) {_log.debug("[SSU] Flooded the RouterInfo " + routerTag(h));}
                } else {
                    if (_log.shouldInfo()) {_log.info("[SSU] Declined request to flood RouterInfo " + routerTag(h));}
                }
            }
        } catch (IllegalArgumentException iae) {
            // generally expired/future RI
            long now = _context.clock().now();
            long published = ri.getPublished();
            // The peer, not the RouterInfo: toString() on that is the whole entry -
            // every address, every option and the full key - on a row whose finding is
            // that the entry was refused, and the hash is what says whose.
            throw new RIException("RouterInfo store failed for " + routerTag(h),
                                  storeFailureReason(now, published), iae);
        }

        _receivedConfirmedIdentity = _receivedUnconfirmedIdentity;
        // deferred relay tag request handling, now that we have the RI
        // formerly in EstablishmentManager.receiveSessionOrTokenReques()
        if (_introductionRequested) {
            String caps = ri.getCapabilities();
            switch (decideIntroduction(ri.getVersion(), caps, getSentPort() >= 1024,
                                       _transport.canIntroduce(isIPv6), _context.random().nextInt(4) == 0)) {
                case INTRO_KEEP:
                    // leave it set to true; createPeerState() will copy to PS2,
                    // who will send the relay tag with ACK 0
                    break;
                case INTRO_BLOCKED:
                    _introductionRequested = false;
                    break;
                default:
                    _introductionRequested = false;
                    // one row per handshake attempt for every old or capped peer,
                    // and no fault in any of them, so this is a debug row
                    if (_log.shouldDebug()) {
                        _log.debug("[SSU] Not offering to relay to Router version " + ri.getVersion() + " caps " + caps + ": " + this);
                    }
                    break;
            }
        }
        createPeerState();
        //_sendHeaderEncryptKey2 calculated below
    }

    /** <p>A yggdrasil IPv6 address starts with 0x02 or 0x03 (first byte 0b0000001x). */
    private static final int YGGDRASIL_FIRST_BYTE_MASK = 0xfe;
    /** <p>First byte of the Yggdrasil protocol. */
    private static final int YGGDRASIL_FIRST_BYTE = 0x02;

    /** <p>Bytes of the source IPv6 prefix that identify an address as this router's own. */
    private static final int IPV6_SELF_PREFIX_BYTES = 8;

    /** <p>SSU 1.0 mtu option value that maps to MIN_MTU; workaround for a bug in 1.9.0. */
    private static final int SSU_V1_MTU_19_BUG = 1276;

    /** <p>A RouterInfo published more than 2 minutes in the future is clock-skewed. */
    private static final long RI_SKEW_FUTURE_WINDOW = 2*60*1000L;

    /** <p>A RouterInfo published more than 1 hour in the past is clock-skewed. */
    private static final long RI_SKEW_PAST_WINDOW = 60*60*1000L;

    /**
     * <p>Result of {@link #selectSessionAddress(List, boolean, byte[])}: the chosen
     * RouterInfo address and, when the peer advertises a different IP than the
     * sender's source address, an explanatory mismatch message.
     *
     * @since 0.9.71+
     */
    static final class AddressSelection {
        /** <p>The selected address, or null when no address qualified. */
        final RouterAddress ra;
        /** <p>Set when the advertised IP differs from the sender's; null otherwise. */
        final String mismatchMessage;

        /**
         * <p>Record the chosen address and any IP-mismatch warning that came with it.
         *
         * @param ra the selected address, or null when no address qualified
         * @param mismatchMessage the advertised-IP mismatch warning, or null when there is none
         */
        AddressSelection(RouterAddress ra, String mismatchMessage) {
            this.ra = ra;
            this.mismatchMessage = mismatchMessage;
        }
    }

    /**
     * <p>The peer's RouterInfo carries no SSU2 address in the family the handshake
     * arrived over, so there is no address to take the MTU and session keys from and
     * no session can be created.
     * <p>A type rather than a message to match: the caller acts on this one, and the
     * same rejection reaches it through a cause chain. The condition is a property of
     * the endpoint - it advertises no address we can reach it on - so it does not
     * resolve between one attempt and the next, and a peer we only stay silent about
     * starts the same handshake again as soon as its own timeout expires. One router
     * logged 32.5 million of these in 13h30m from 736 endpoints, a median of 37,887
     * attempts per endpoint-minute, every one of them paid for with a SessionCreated
     * we sent and then contradicted.
     *
     * @since 0.9.72+
     */
    static final class AddressFamilyFault extends DataFormatException {

        /** <p>Serial version for a throwable that may cross an object stream. */
        private static final long serialVersionUID = 1L;

        /**
         * <p>Record which family the peer has no address in.
         *
         * @param msg what was missing, for the log row that names the reason
         */
        AddressFamilyFault(String msg) {super(msg);}
    }

    /**
     * <p>Choose the RouterInfo address this session negotiates with, given the
     * sender's IP family, so the caller can determine the MTU and keys. The
     * rules mirror the SSU2 handshake:
     * <ul>
     * <li>with several addresses, an address with no "s" option is skipped, as it
     * is not reachable as SSU2</li>
     * <li>an address is skipped when its host is not compatible with the sender's
     * IP family, unless the capacity bit marks it usable</li>
     * <li>an address is skipped when it advertises the sender's own IP (yggdrasil
     * addresses and a matching IPv6 source prefix cannot be ourselves)</li>
     * <li>an address that advertises a different IP than the sender's source
     * address is selected but flagged, so the caller can ban it after the
     * signature is verified</li>
     * </ul>
     *
     * @param addrs the addresses from the peer's RouterInfo, in preference order
     * @param isIPv6 true if the sender connected over IPv6
     * @param aliceIP the sender's source IP bytes (4 for IPv4, 16 for IPv6)
     * @return the selection; <code>ra</code> is null when no address qualified
     * @since 0.9.71+
     */
    static AddressSelection selectSessionAddress(List<RouterAddress> addrs, boolean isIPv6, byte[] aliceIP) {
        for (RouterAddress addr : addrs) {
            // an SSU address with no "s" option is not reachable as SSU2
            if (addrs.size() > 1 && addr.getTransportStyle().equals("SSU") && addr.getOption("s") == null) {
                continue;
            }
            String host = addr.getHost();
            if (host == null) {host = "";}
            String caps = addr.getOption(UDPAddress.PROP_CAPACITY);
            if (caps == null) {caps = "";}
            if (isIPv6 && !host.contains(":") && !caps.contains(TransportImpl.CAP_IPV6)) {continue;}
            else if (!isIPv6 && !host.contains(".") && !caps.contains(TransportImpl.CAP_IPV4)) {continue;}
            String mismatchMessage = null;
            byte[] infoIP = addr.getIP();
            if (infoIP != null && infoIP.length == aliceIP.length) {
                if (isIPv6) {
                    if (((infoIP[0]) & YGGDRASIL_FIRST_BYTE_MASK) == YGGDRASIL_FIRST_BYTE) {continue;} // ygg
                    if (DataHelper.eq(aliceIP, 0, infoIP, 0, IPV6_SELF_PREFIX_BYTES)) {continue;}
                } else {
                    if (DataHelper.eq(aliceIP, infoIP)) {continue;}
                }
                // We will ban and throw below after checking signature.
                // Name both endpoints instead of appending the RouterInfo: its
                // toString() dumps every address, transport and option, and the
                // ban log already records the whole thing.
                mismatchMessage = "IP mismatch -> RouterInfo advertises " + host + ':' +
                                  addr.getPort() + ", the session arrived from " +
                                  Addresses.toString(aliceIP);
            }
            return new AddressSelection(addr, mismatchMessage);
        }
        return new AddressSelection(null, null);
    }

    /**
     * <p>Resolve the session MTU from the peer's "mtu" option. Pure decision logic:
     * a missing, unparsable or negative value falls back to the SSU2 default, the
     * 1.9.0 workaround maps 1276 to MIN_MTU for an SSU 1 address, and any other
     * value is clamped into the SSU2 range. A declared MTU below MIN_MTU, other
     * than the workaround, is rejected.
     * <p>The range does not depend on the address style or the IP family. An SSU 1
     * style address is still an SSU2 session - this fork has no SSU v1 packet
     * builder - so the v1 ranges would size a session that never runs v1, and the
     * two sets differ only by a few bytes at each end.
     * <p>A negative value is not a frame-size claim the way a small positive one is
     * - it is the "unspecified" marker, and {@link MTU#rectify} reads a negative
     * that way for our own interface MTU, clamping it to the floor instead of
     * rejecting it. Refusing it here costs more than it protects: the check runs
     * before the RouterInfo is stored, so a peer that publishes {@code mtu=-1} is
     * never learned about at all. Measured on a live router on 2026-12-23, 34
     * distinct peers did exactly that in one afternoon's logs, each retrying a
     * session that could never complete.
     *
     * @param ra the negotiated SSU2/SSU address
     * @return the effective MTU
     * @throws RIException with REASON_OPTIONS if a declared MTU is below MIN_MTU
     * @since 0.9.71+
     */
    static int parseMTU(RouterAddress ra) throws RIException {
        String smtu = ra.getOption(UDPAddress.PROP_MTU);
        int mtu = 0;
        try {mtu = Integer.parseInt(smtu);}
        catch (NumberFormatException nfe) { /* ignored */ }
        if (mtu < 0) {
            // "unspecified", not "too small" - fall through to the default below
            mtu = 0;
        }
        if (mtu == 0) {return PeerState2.DEFAULT_MTU;}
        // workaround for a bug in 1.9.0 - an SSU 1 address publishing this value
        // meant its own minimum, not a too-small MTU
        if (mtu == SSU_V1_MTU_19_BUG && ra.getTransportStyle().equals(UDPTransport.STYLE))
            {return PeerState2.MIN_MTU;}
        // if too small, give up now
        if (mtu < PeerState2.MIN_MTU) {throw new RIException("MTU too small " + mtu, REASON_OPTIONS);}
        return Math.min(Math.max(mtu, PeerState2.MIN_MTU), PeerState2.MAX_MTU);
    }

    /**
     * <p>Classify a RouterInfo store failure - generally an expired or
     * future-dated RouterInfo that the netDb rejected - into a termination
     * reason.
     *
     * @param now current clock time
     * @param published the RI's publication date
     * @return REASON_SKEW when the publication date is outside the accepted skew
     *         window, otherwise REASON_MSG3
     * @since 0.9.71+
     */
    static int storeFailureReason(long now, long published) {
        if (published > now + RI_SKEW_FUTURE_WINDOW || published < now - RI_SKEW_PAST_WINDOW) {return REASON_SKEW;}
        return REASON_MSG3;
    }

    /**
     * <p>Decode and verify the SSU2 IKey/S options of the negotiated RouterInfo
     * address and verify that the peer's S key matches the X25519 public key
     * already derived from the handshake. Throws before any session state is
     * modified, so a malformed or dishonest RouterInfo cannot corrupt the
     * established keys.
     *
     * @param ra the negotiated address; must carry the "i" and "s" options
     * @param publicKey the X25519 public key from {@code _handshakeState}
     * @return the verified IKey, to install as the send header key
     * @throws DataFormatException with a type-specific message on any bad key or
     *                             an S/public-key mismatch
     * @since 0.9.71+
     */
    static byte[] parseSessionKeys(RouterAddress ra, byte[] publicKey) throws DataFormatException {
        String siv = ra.getOption("i");
        if (siv == null) {throw new DataFormatException("No SSU2 IKey");}
        byte[] ik = Base64.decode(siv);
        if (ik == null) {throw new DataFormatException("BAD SSU2 IKey");}
        if (ik.length != KEY_LEN) {throw new DataFormatException("BAD SSU2 IKey length");}
        String ss = ra.getOption("s");
        if (ss == null) {throw new DataFormatException("No SSU2 S");}
        byte[] s = Base64.decode(ss);
        if (s == null) {throw new DataFormatException("BAD SSU2 S");}
        if (s.length != KEY_LEN) {throw new DataFormatException("BAD SSU2 S length");}
        if (!DataHelper.eqCT(s, 0, publicKey, 0, KEY_LEN)) {throw new DataFormatException("S mismatch in RouterInfo");}
        return ik;
    }

    /** <p>Keep the introduction request; {@link #createPeerState()} sends the relay tag with ACK 0. */
    static final int INTRO_KEEP = 0;
    /** <p>Drop it: a temporary sent port or no introduction support on the peer's family. */
    static final int INTRO_BLOCKED = 1;
    /** <p>Drop it: the peer's version is too old to relay to. */
    static final int INTRO_VERSION = 2;
    /** <p>Drop it: the peer advertises itself reachable; relaying is not required. */
    static final int INTRO_OPPORTUNISTIC = 3;

    /**
     * <p>Decide whether a deferred relay-tag request survives once the peer's
     * RouterInfo is known. Pure decision logic so the branch table is testable:
     * <ul>
     * <li>we cannot relay while our sent port is a temporary one or the transport
     * does not support introduction on the peer's IP family</li>
     * <li>we do not relay to routers running older than {@link #MIN_RELAY_VERSION}</li>
     * <li>when the peer already advertises itself reachable we only relay on a
     * 1-in-4 draw - the peer is likely starting up and simply unaware of its
     * reachability</li>
     * </ul>
     *
     * @param version the peer's RouterInfo version string
     * @param caps the peer's RouterInfo capabilities, or null
     * @param sentPortOk true if our sent port is a real, stable port (at least 1024)
     * @param canIntroduce true if the transport can introduce on the peer's IP family
     * @param randomKeep the pre-rolled 1-in-4 opportunistic keep draw
     * @return {@link #INTRO_KEEP}, {@link #INTRO_BLOCKED}, {@link #INTRO_VERSION}
     *         or {@link #INTRO_OPPORTUNISTIC}
     * @since 0.9.71+
     */
    static int decideIntroduction(String version, String caps, boolean sentPortOk, boolean canIntroduce, boolean randomKeep) {
        if (!sentPortOk || !canIntroduce) {return INTRO_BLOCKED;}
        if (VersionComparator.comp(version, MIN_RELAY_VERSION) < 0) {return INTRO_VERSION;}
        if (caps != null && caps.indexOf(Router.CAPABILITY_REACHABLE) >= 0 && !randomKeep) {return INTRO_OPPORTUNISTIC;}
        return INTRO_KEEP;
    }

    /**
     * <p>
     * Validates the RouterInfo for banning conditions and throws RIException if any issue is found.
     * Checks:
     * - Valid publication date
     * - Banned status
     * - Network ID match
     * - IP match
     * - SSU2 version
     * - Old/slow router status
     * - Floodfill that advertises unlimited bandwidth but takes no tunnels.
     *
     * @param ri the received RouterInfo to validate
     * @param ra the peer's selected RouterAddress for this session
     * @param mismatchMessage address mismatch warning from the address selection, null if none
     * @throws RIException if the RouterInfo fails any of the checks above
     */
    private void validateRouterInfo(RouterInfo ri, RouterAddress ra, String mismatchMessage) throws RIException {
        Hash h = _receivedUnconfirmedIdentity.calculateHash();
        boolean isBanned = _context.banlist().isBanlisted(h);
        String ipPort = Addresses.toString(_aliceIP, _alicePort);

        if (isBanned) {
            if (ri.verifySignature()) {
                _context.blocklist().add(_aliceIP);
            }
            throw new RIException("Router is banned " + routerTag(h), REASON_BANNED);
        }

        if (ri.getNetworkId() != _context.router().getNetworkID()) {
            if (ri.verifySignature()) {
                _context.blocklist().add(_aliceIP);
            }
            throw new RIException("SSU2 network ID mismatch", REASON_NETID);
        }

        if (ri.getPublished() < 0) {
            // A parsed RI that carries a negative date: the signature check
            // re-serialises it, so it works and decides the blocklist.
            throw rejectPublicationDate(ri, h, ipPort, isBanned, ri.verifySignature());
        }

        if (mismatchMessage != null) {
            _context.banlist().banlistRouter(h, "Invalid SSU address",
                                             null, null, _context.clock().now() + ADDR_BAN_DURATION);
            _banLogger.logBan(h, ipPort, "Invalid SSU address", ADDR_BAN_DURATION, ri);
            _context.commSystem().forceDisconnect(h, "Invalid SSU address");
            if (_log.shouldWarn() && !isBanned) {
                // One row per minute, not per newly banned peer: 129 of these in a
                // 3h19m window on a live router, and every banned peer is already in
                // the ban log file with its hash, IP:port and the duration.
                _log.warnThrottled("ssu2-addr-ban", addrBanRow(h.toShortBase64()));
            }
            if (ri.verifySignature()) {
                _context.blocklist().add(_aliceIP);
            }
            throw new RIException(mismatchMessage, REASON_BANNED);
        }

        if (!"2".equals(ra.getOption("v"))) {
            throw new RIException("BAD SSU2 v", REASON_VERSION);
        }

        if (UDPAddress.tooManyIntroducers(ra)) {
            // More introducers than the spec allows; the address is unusable
            // either way, so the session is always dropped. Whether the verified
            // identity is also banned is the operator's call - see the
            // introducer toggle on /configban.
            boolean ban = _context.banlist().isIntroducerBanEnabled();
            if (ban) {
                _context.banlist().banlistRouter(h, "Too many introducers", null, null,
                                                 _context.clock().now() + ADDR_BAN_DURATION);
                _banLogger.logBan(h, ipPort, "Too many introducers", ADDR_BAN_DURATION, ri);
            }
            if (ban && _log.shouldWarn() && !isBanned) {
                // One row per minute, not per newly banned peer: 357 peers hit
                // this limit in 92 minutes, and every one of them is already in
                // the ban log file with hash, IP:port and the term.
                _log.warnThrottled("introducer-ban", introducerBanRow(h.toShortBase64()));
            } else if (!ban && _log.shouldInfo()) {
                _log.infoThrottled("introducer-drop",
                                   "Disconnecting from Router [" + h.toShortBase64() +
                                   "] -> More than " + UDPAddress.MAX_INTRODUCERS + " introducers");
            }
            _context.commSystem().forceDisconnect(h, "Too many introducers");
            throw new RIException("Too many introducers " + routerTag(h), REASON_BANNED);
        }

        String cap = ri.getCapabilities();
        String bw = ri.getBandwidthTier();
        boolean reachable = cap != null && cap.indexOf(Router.CAPABILITY_REACHABLE) >= 0;
        boolean isSlow = (cap != null && !cap.isEmpty()) &&
                         (bw.equals("K") || bw.equals("L") || bw.equals("M") || bw.equals("N"));
        String version = ri.getVersion();
        boolean isOld = VersionComparator.comp(version, "0.9.66") < 0;

        if (!reachable && isSlow && isOld) {
            _context.banlist().banlistRouter(h, "Old and slow (" + version + " / " + bw + "U)",
                                             null, null, _context.clock().now() + 60 * 60 * 1000L);
            _banLogger.logBan(h, ipPort, "Old and slow (" + version + " / " + bw + "U)", 60 * 60 * 1000L, ri);
            if (ri.verifySignature()) {
                _context.blocklist().add(_aliceIP);
            }
            if (_log.shouldInfo() && !isBanned) {
                _log.info("Banning for 1h and disconnecting from Router [" +
                          h.toShortBase64() + "] -> " + version + " / " + bw + "U");
            }
            _context.commSystem().forceDisconnect(h, "Old and slow (" + version + ")");
            throw new RIException("Old and slow " + routerTag(h), REASON_BANNED);
        }

        if (refusesTunnels(cap, version)) {
            long duration = _context.netDb().floodfillEnabled() ? 30 * 60 * 1000L : 60 * 60 * 1000L;
            _context.banlist().banlistRouter(h, "Refuses tunnels", null, null,
                                             _context.clock().now() + duration);
            _banLogger.logBan(h, ipPort, "Refuses tunnels", duration, ri);
            if (ri.verifySignature()) {
                _context.blocklist().add(_aliceIP);
            }
            if (_log.shouldInfo() && !isBanned) {
                _log.info("Banning for " + DataHelper.formatDuration(duration) +
                          " and disconnecting from Router [" + h.toShortBase64() +
                          "] -> Floodfill refusing tunnels");
            }
            _context.commSystem().forceDisconnect(h, "Refuses tunnels");
            throw new RIException("Refuses tunnels " + routerTag(h), REASON_BANNED);
        }
    }

    /**
     * <p>A peer as the bracketed six-character base64 the console log linkifier parses as
     * a router.
     * <p>Every rejection in this class names the peer it is about, and a bare
     * {@code Hash} in a message is the full 43-character base64 with nothing around it:
     * dead text in the log page, a value too long for the line, and one that repeats on
     * every row for the same peer. A hash that has no data yet degrades to a word rather
     * than to "null" or an empty pair of brackets the linkifier would misread.
     *
     * @param h the peer's hash, null tolerated
     * @return the tag, {@code [xxxxxx]}, never null
     * @since 0.9.72+
     */
    static String routerTag(Hash h) {
        String b64 = h != null ? h.toShortBase64() : null;
        return '[' + (b64 != null ? b64 : "unknown") + ']';
    }

    /**
     * <p>True for the capability combination that bans an inbound session: a
     * floodfill (f) advertising the unlimited bandwidth tier (X) that also takes
     * no new tunnels (G). Such a peer answers stores, handshakes and lookups and
     * relays nothing, so the session is worth nothing to us. Only the 0.9.67
     * population shipped that combination, so the version is part of the test -
     * on any other release the caps are an unusual but valid configuration.
     *
     * @param cap the peer's capability string, null if the router info has none
     * @param version the peer's version string, as the router info reports it
     * @return true if the peer is a floodfill refusing tunnels
     * @since 0.9.72+
     */
    static boolean refusesTunnels(String cap, String version) {
        return cap != null &&
               cap.indexOf(Router.CAPABILITY_NO_TUNNELS) >= 0 &&
               cap.indexOf(Router.CAPABILITY_BW_UNLIMITED) >= 0 &&
               cap.indexOf(FloodfillNetworkDatabaseFacade.CAPABILITY_FLOODFILL) >= 0 &&
               version.equals("0.9.67");
    }

    /** <p>How long a router info with an unusable publication date bans the identity. */
    private static final long PUB_DATE_BAN_DURATION = 24 * 60 * 60 * 1000L;

    /** <p>How long an address the router info does not describe bans the identity. */
    private static final long ADDR_BAN_DURATION = 4 * 60 * 60 * 1000L;

    /**
     * <p>Drops the session over a router info whose publication date is not
     * usable: a negative date in a parsed router info, or the -1 the SSU2
     * payload parser puts on one whose signature verified but whose body did not
     * parse. The session is always dropped, because the router info is unusable
     * either way; the identity is banlisted only while the publication-date
     * toggle on /configban is on, and the address is blocklisted whenever the
     * signature was checked over the bytes the peer actually sent.
     *
     * <p>Both call sites need the same policy. The parse-recovery path used to
     * throw here from {@link #gotRI} with no ban at all, because a recovered
     * router info carries no address and the address selection below would fail
     * first - so the peer that sent a signed router info we could not parse was
     * disconnected, counted nothing, and came back next packet.
     *
     * @param ri the router info being rejected
     * @param h its identity hash
     * @param ipPort the peer's address, for the ban log
     * @param isBanned whether the hash is already banlisted, so the log does not repeat it
     * @param signatureVerified true if the signature was verified over the wire bytes
     * @return the exception the caller throws
     * @since 0.9.72+
     */
    private RIException rejectPublicationDate(RouterInfo ri, Hash h, String ipPort, boolean isBanned,
                                              boolean signatureVerified) {
        if (signatureVerified) {
            _context.blocklist().add(_aliceIP);
        }
        boolean ban = _context.banlist().isPubDateBanEnabled();
        if (ban) {
            _context.banlist().banlistRouter(h, "Invalid publication date", null, null,
                                             _context.clock().now() + PUB_DATE_BAN_DURATION);
            _banLogger.logBan(h, ipPort, "Invalid publication date", PUB_DATE_BAN_DURATION, ri);
        }
        if (ban && _log.shouldWarn() && !isBanned) {
            // One row per minute, not per newly banned peer: 95 of these in a 3h19m
            // window on a live router, and every banned peer is already in the ban log
            // file with its hash, IP:port and the term.
            _log.warnThrottled("ssu2-pubdate-ban", pubDateBanRow(h.toShortBase64()));
        } else if (!ban && _log.shouldInfo()) {
            _log.infoThrottled("ssu2-pubdate-drop", pubDateDropRow(h.toShortBase64()));
        }
        return new RIException("Invalid publication date in RouterInfo", REASON_BANNED);
    }

    /**
     * <p>The row for an identity banned over an address its router info does not describe.
     *
     * @param shortHash the peer's 6-character base64 hash, as the row names it
     * @return the row, one line, never null
     * @since 0.9.72+
     */
    static String addrBanRow(String shortHash) {
        return banRow(shortHash, ADDR_BAN_DURATION, "Invalid SSU address");
    }

    /**
     * <p>The row for an identity banned over an address advertising more introducers than the
     * spec allows.
     *
     * @param shortHash the peer's 6-character base64 hash, as the row names it
     * @return the row, one line, never null
     * @since 0.9.72+
     */
    static String introducerBanRow(String shortHash) {
        return banRow(shortHash, ADDR_BAN_DURATION,
                      "More than " + UDPAddress.MAX_INTRODUCERS + " introducers");
    }

    /**
     * <p>The row for an identity banned over an unusable publication date.
     *
     * @param shortHash the peer's 6-character base64 hash, as the row names it
     * @return the row, one line, never null
     * @since 0.9.72+
     */
    static String pubDateBanRow(String shortHash) {
        return banRow(shortHash, PUB_DATE_BAN_DURATION, "Invalid publication date");
    }

    /**
     * <p>The row for a peer dropped over an unusable publication date while the ban toggle is
     * off, so the only finding is that the session went away.
     *
     * @param shortHash the peer's 6-character base64 hash, as the row names it
     * @return the row, one line, never null
     * @since 0.9.72+
     */
    static String pubDateDropRow(String shortHash) {
        return "Disconnecting from Router [" + shortHash + "] -> Invalid publication date";
    }

    /**
     * <p>The shared shape of the three ban rows this class writes: the term in words, the peer
     * by its bracketed hash, then the finding after the arrow.
     * <p>The term used to be a literal - {@code "Banning for 4h"} beside a ban written with
     * {@code 4 * 60 * 60 * 1000L} three statements earlier - so changing the term changed the
     * log to say something the ban list did not. Taking it from the duration the ban is
     * written with is what keeps the two in step, and {@link DataHelper#formatDuration} picks
     * the unit, so a term under an hour does not print as {@code 0s}.
     *
     * @param shortHash the peer's 6-character base64 hash, as the row names it
     * @param duration how long the ban runs, in ms, the same value handed to the ban list
     * @param finding what was wrong with the router info
     * @return the row, one line, never null
     * @since 0.9.72+
     */
    private static String banRow(String shortHash, long duration, String finding) {
        return "Banning for " + DataHelper.formatDuration(duration) +
               " and disconnecting from Router [" + shortHash + "] -> " + finding;
    }

    /**
     * <p>Got an RI fragment block.
     */
    @Override
    public void gotRIFragment(byte[] data, boolean isHandshake, boolean flood, boolean isGzipped, int frag, int totalFrags) {
        if (_log.shouldDebug()) {
            _log.debug("[SSU] Received RouterInfo fragment -> Fragment " + frag +
                             " of " + totalFrags);
        }
        // not supported, we fragment the whole message now
        throw new IllegalStateException("Fragmented RouterInfo");
    }

    /**
     * <p>Got an Address block.
     */
    @Override
    public void gotAddress(byte[] ip, int port) {
        if (_log.shouldDebug()) {_log.debug("[SSU] Received IP address: " + Addresses.toString(ip, port));}
        _bobIP = ip;
        // final, see super
    }

    /**
     * <p>Got a RelayTagRequest block.
     */
    @Override
    public void gotRelayTagRequest() {
        if (_log.shouldDebug()) {_log.debug("[SSU] Received RelayTagRequest on " + this);}
        _introductionRequested = true;
    }

    /**
     * <p>Got a RelayTag block.
     */
    @Override
    public void gotRelayTag(long tag) {
        // intentionally empty - relay tags are not applicable to inbound connections
    }

    /**
     * <p>Got a RelayRequest block.
     */
    public void gotRelayRequest(byte[] data) {
        if (_receivedConfirmedIdentity == null) {
            throw new IllegalStateException("RouterInfo must be sent first");
        }
    }

    /**
     * <p>Got a RelayResponse block.
     */
    @Override
    public void gotRelayResponse(int status, byte[] data) {
        if (_receivedConfirmedIdentity == null) {
            throw new IllegalStateException("RouterInfo must be sent first");
        }
    }

    /**
     * <p>Got a RelayIntro block.
     */
    @Override
    public void gotRelayIntro(Hash aliceHash, byte[] data) {
        if (_receivedConfirmedIdentity == null) {
            throw new IllegalStateException("RouterInfo must be sent first");
        }
    }

    /**
     * <p>Got a PeerTest block.
     */
    public void gotPeerTest(int msg, int status, Hash h, byte[] data) {
        if (_receivedConfirmedIdentity == null) {
            throw new IllegalStateException("RouterInfo must be sent first");
        }
        _transport.getPeerTestManager().receiveTest(_remoteHostId, _pstate, msg, status, h, data);
    }

    /**
     * <p>Got a Token block.
     */
    @Override
    public void gotToken(long token, long expires) {
        if (_log.shouldDebug()) {
            _log.debug("[SSU] Received Token: " + token + " expires " + DataHelper.formatTime(expires) + " on " + this);
        }
        if (_receivedConfirmedIdentity == null) {
            throw new IllegalStateException("RouterInfo must be sent first");
        }
        _transport.getEstablisher().addOutboundToken(_remoteHostId, token, expires);
    }

    /**
     * <p>Got an I2NP block.
     */
    @Override
    public void gotI2NP(I2NPMessage msg) {
        if (_log.shouldDebug()) {_log.debug("[SSU] Received I2NP block: " + msg);}
        if (getState() != InboundState.IB_STATE_CREATED_SENT) {
            throw new IllegalStateException("I2NP in Session Request");
        }
        if (_receivedConfirmedIdentity == null) {
            throw new IllegalStateException("RouterInfo must be sent first");
        }
        // pass to PeerState2
        _pstate.gotI2NP(msg);
    }

    /**
     * <p>Got a Fragment block.
     */
    @Override
    public void gotFragment(byte[] data, int off, int len, long messageID, int frag, boolean isLast) throws DataFormatException {
        if (_log.shouldDebug()) {_log.debug("[SSU] Received FRAGMENT block: " + messageID);}
        if (getState() != InboundState.IB_STATE_CREATED_SENT) {
            throw new IllegalStateException("I2NP in Session Request");
        }
        if (_receivedConfirmedIdentity == null) {
            throw new IllegalStateException("RouterInfo must be sent first");
        }
        // pass to PeerState2
        _pstate.gotFragment(data, off, len, messageID, frag, isLast);
    }

    /**
     * <p>Got an ACK block.
     */
    public void gotACK(long ackThru, int acks, byte[] ranges) {
        throw new IllegalStateException("ACK in Handshake");
    }

    /**
     * <p>Got a Termination block.
     */
    public void gotTermination(int reason, long count) {
        // The count goes to the transport's one tally row a minute; the peer is
        // named here, at DEBUG, for whoever has the class turned up.
        if (_log.shouldDebug()) {
            _log.debug("[SSU] Received TERMINATION block -> " + SSU2Util.terminationCodeToString(reason)
                       + (count > 0 ? " * Destroyed sessions: " + count : "")
                       + "\n* " + toShortString());
        }
        _transport.getEstablisher().tallyTermination(reason);
        // this sets the state to FAILED
        fail();
        _transport.getEstablisher().receiveSessionDestroy(_remoteHostId);
    }

    /**
     * <p>Got a PathChallenge block.
     */
    public void gotPathChallenge(RemoteHostId from, byte[] data) {
        throw new IllegalStateException("BAD block in handshake");
    }

    /**
     * <p>Got a PathResponse block.
     */
    public void gotPathResponse(RemoteHostId from, byte[] data) {
        throw new IllegalStateException("BAD block in handshake");
    }

    /**
     * <p>Marks the attempt failed and destroys the handshake state.
     *
     * @since 0.9.56
     */
    @Override
    public synchronized void fail() {
        _handshakeState.destroy();
        // release any pooled data packets queued before the PeerState was created,
        // otherwise they leak on a failed/out-of-order establish (case 1 in
        // queuePossibleDataPacket). getPeerState() only releases them on success.
        if (_queuedDataPackets != null) {
            for (UDPPacket packet : _queuedDataPackets) {
                packet.release();
            }
            _queuedDataPackets.clear();
        }
        super.fail();
    }

    /**
     * <p>The SSU2 send connection ID.
     *
     * @return the 64-bit connection ID used on our outbound packets
     */
    public long getSendConnID() {return _sendConnID;}
    /**
     * <p>The rcv conn ID.
     * @return the 64-bit connection ID used by the peer on its packets
     */
    public long getRcvConnID() {return _rcvConnID;}
    /**
     * <p>Read the token this session presented to the peer.
     * @return the SessionRequest token value
     */
    public long getToken() {return _token;}
    /**
     * <p>Look up the next inbound establishment token for this session's peer.
     *
     * @return the token, or null for an IPv4 peer behind a symmetric NAT, where
     *         a fresh token cannot be attributed to the correct session
     */
    public EstablishmentManager.Token getNextToken() {
        if (_aliceIP.length == 4 && _transport.isSymNatted()) {return null;}
        return _transport.getEstablisher().getInboundToken(_remoteHostId);
    }
    /**
     * <p>Read the handshake progress for this session.
     * @return the current handshake state
     */
    public HandshakeState getHandshakeState() {return _handshakeState;}
    /**
     * <p>First header encryption key for packets sent to the peer.
     *
     * @return the key bytes
     */
    public byte[] getSendHeaderEncryptKey1() {return _sendHeaderEncryptKey1;}
    /**
     * <p>First header encryption key for packets received from the peer.
     *
     * @return the key bytes
     */
    public byte[] getRcvHeaderEncryptKey1() {return _transport.getSSU2StaticIntroKey();}
    /**
     * <p>Second header encryption key for packets sent to the peer.
     *
     * @return the key bytes
     */
    public byte[] getSendHeaderEncryptKey2() {return _sendHeaderEncryptKey2;}
    /**
     * <p>Second header encryption key for packets received from the peer.
     *
     * @return the key bytes
     */
    public synchronized byte[] getRcvHeaderEncryptKey2() {return _rcvHeaderEncryptKey2;}
    /**
     * <p>Read the peer address this session is talking to.
     * @return the address the peer connected from
     */
    public InetSocketAddress getSentAddress() {return _aliceSocketAddress;}

    /**
     * <p>Record that we sent the SessionCreated packet.
     */
    @Override
    public synchronized void createdPacketSent() {
        /// todo state check
        if (_rcvHeaderEncryptKey2 == null) {
            _rcvHeaderEncryptKey2 = SSU2Util.hkdf(_context, _handshakeState.getChainingKey(), "SessionConfirmed");
        }
        _lastSend = _context.clock().now();
        long delay;
        if (_createdSentCount == 0) {delay = RETRANSMIT_DELAY;}
        else {delay = Math.min(RETRANSMIT_DELAY << _createdSentCount, getMaxDelay());}
        _createdSentCount++;
        _nextSend = _lastSend + delay;
        _currentState = InboundState.IB_STATE_CREATED_SENT;
    }


    /** <p>Note that we just sent a Retry packet. */
    public synchronized void retryPacketSent() {
        // retry after clock skew
        if (_currentState == InboundState.IB_STATE_FAILED) {return;}
        if (_currentState != InboundState.IB_STATE_RETRY_SENT &&
            _currentState != InboundState.IB_STATE_REQUEST_BAD_TOKEN_RECEIVED &&
            _currentState != InboundState.IB_STATE_TOKEN_REQUEST_RECEIVED) {
            throw new IllegalStateException("BAD state for Retry Sent: " + _currentState);
        }
        _lastSend = _context.clock().now();
        if (_currentState == InboundState.IB_STATE_RETRY_SENT) {
            // We received a retransmitted token request and resent the retry.
            // It will not really be retransmitted; the peer has a few seconds to respond.
            //
            // Schedule the next send at the attempt's own expiry, not at a flat five retransmit
            // delays. Those two used to coincide by accident - with the deadline computed as the
            // earlier of the base and the retry budget, 4000 and 3750 resolved to 3750 - and
            // when they drifted apart the state became due for a resend while still short of its
            // deadline, so the establisher spun through the gap retransmitting and logging at WARN
            // on every pass: 790k lines in six seconds. Deriving next-send from the same budget
            // the expiry uses keeps them identical, so a state is never both due and unexpired.
            _nextSend = _establishBegin + EstablishmentManager.inboundEstablishBudget(
                            _currentState == InboundState.IB_STATE_RETRY_SENT,
                            EstablishmentManager.getMaxIbEstablishTime(),
                            EstablishmentManager.getIbRetrySentMaxTime()) + 1;
            // DEBUG: a retransmit is the handshake working as designed, not a fault
            if (_log.shouldDebug())
                _log.debug("[SSU] Retransmit RETRY on " + this);
        } else {
        _currentState = InboundState.IB_STATE_RETRY_SENT;
        // Won't really be retransmitted, they have 5 sec to respond or
        // EstablishmentManager.handleInbound() will fail the connection
        // Alice will retransmit at 1 and 3 seconds, so wait 5
        // We're not going to wait for the 3rd retx at 7 seconds.
        _nextSend = _lastSend + (5 * RETRANSMIT_DELAY);
        }
    }

    /**
     * <p>
     * All exceptions thrown from here will be fatal. {@link #fail()} will be called before throwing.
     * @param packet the retried Session Request or Token Request, header encryption removed
     * @throws GeneralSecurityException if the packet fails address, connection ID, token,
     *                                  version or clock-skew validation; fail() has already been called
     */
    public synchronized void receiveSessionOrTokenRequestAfterRetry(UDPPacket packet) throws GeneralSecurityException {
        try {
            locked_receiveSessionOrTokenRequestAfterRetry(packet);
        } catch (GeneralSecurityException gse) {
            if (_log.shouldDebug())
                _log.debug("[SSU] Session or Token Request error after retry", gse);
            // fail inside synch rather than have Est. Mgr. do it to prevent races
            fail();
            throw gse;
        }
    }

    /**
     * <p>Process a session or token request after a retry, with the lock held.
     *
     * @param packet the repeated SessionRequest or TokenRequest packet from the peer
     * @throws GeneralSecurityException if the source address does not match the
     *                                  initiator's, or decrypting or validating the request fails
     * @since 0.9.56
     */
    private void locked_receiveSessionOrTokenRequestAfterRetry(UDPPacket packet) throws GeneralSecurityException {
        DatagramPacket pkt = packet.getPacket();
        SocketAddress from = pkt.getSocketAddress();
        if (!from.equals(_aliceSocketAddress)) {
            throw new GeneralSecurityException("Address mismatch -> Request: " + addressText(_aliceSocketAddress) +
                                               " Confirmed: " + addressText(from));
        }
        int off = pkt.getOffset();
        int len = pkt.getLength();
        byte[] data = pkt.getData();
        long rid = DataHelper.fromLong8(data, off);
        if (rid != _rcvConnID) {
            throw new GeneralSecurityException(SSU2Util.idMismatch("Connection ID", _rcvConnID, rid));
        }
        long sid = DataHelper.fromLong8(data, off + 16);
        if (sid != _sendConnID) {
            throw new GeneralSecurityException(SSU2Util.idMismatch("Connection ID", _sendConnID, sid));
        }

        int type = data[off + TYPE_OFFSET] & 0xff;
        if (_currentState != InboundState.IB_STATE_RETRY_SENT) {
            // not fatal
            if (_log.shouldWarn()) {
                _log.warn(lateRequestRow(headerTypeLabel(type), toShortString()));
            }
            return;
        }
        if (type == TOKEN_REQUEST_FLAG_BYTE) {
            // A retransmitted token request is the handshake working as designed,
            // so DEBUG rather than WARN
            if (_log.shouldDebug())
                _log.debug("[SSU] Received RETRANSMIT Token Request on: " + this);
            // Est. mgr will resend retry and call retryPacketSent()
            // Note that Java I2P < 0.9.57 doesn't handle retransmitted retries correctly,
            // so this won't work for them
            long now = _context.clock().now();
            // rate limit
            _nextSend = Math.max(now, _lastSend + 750);
            return;
        }
        if (_log.shouldDebug())
            _log.debug("[SSU] Received Session Request after retry on: " + this);
        long token = DataHelper.fromLong8(data, off + 24);
        if (token != _token) {
            // most likely a retransmitted session request with the old invalid token
            // TODO should we retransmit retry in this case?
            throw new GeneralSecurityException(SSU2Util.idMismatch("Token", _token, token));
        }
        _handshakeState.start();
        int overhead = LONG_HEADER_SIZE + KEY_LEN + MAC_LEN;
        switch (_version) {
            case 2:
                break;
            case 3: {
                overhead += pqRequestExtra(_version);
                _handshakeState.mixHash(_context.routerHash().getData(), 0, 32);
                boolean isIPv6 = _aliceIP.length == 16;
                int ipOverhead = (isIPv6 ? PacketBuilder2.IPV6_HEADER_SIZE : PacketBuilder2.IP_HEADER_SIZE) + PacketBuilder2.UDP_HEADER_SIZE;
                int mtu = Math.max(PeerState2.MIN_MTU, len + ipOverhead);
                if (mtu > _mtu)
                    _mtu = mtu;
                break;
            }
            case 4: {
                overhead += pqRequestExtra(_version);
                _handshakeState.mixHash(_context.routerHash().getData(), 0, 32);
                boolean isIPv6 = _aliceIP.length == 16;
                int ipOverhead = (isIPv6 ? PacketBuilder2.IPV6_HEADER_SIZE : PacketBuilder2.IP_HEADER_SIZE) + PacketBuilder2.UDP_HEADER_SIZE;
                int min = isIPv6 ? PeerState2.MIN_MLKEM768_IPV6_MTU : PeerState2.MIN_MLKEM768_IPV4_MTU;
                int mtu = Math.max(min, len + ipOverhead);
                if (mtu > _mtu)
                    _mtu = mtu;
                break;
            }
            default:
                throw new GeneralSecurityException("Bad version " + _version +
                                                   " in session/token request from " +
                                                   addressText(_aliceSocketAddress));
        }
        _handshakeState.mixHash(data, off, 32);

        // decrypt in-place
        try {
            _handshakeState.readMessage(data, off + LONG_HEADER_SIZE, len - LONG_HEADER_SIZE, data, off + LONG_HEADER_SIZE);
        } catch (GeneralSecurityException gse) {
            if (_log.shouldDebug())
                _log.debug("[SSU] Session Request error -> State at failure: " + _handshakeState + '\n' + net.i2p.util.HexDump.dump(data, off, len), gse);
            throw gse;
        }

        _timeReceived = 0;
        processPayload(data, off + LONG_HEADER_SIZE, len - overhead, true);
        packetReceived();
        if (_currentState == InboundState.IB_STATE_FAILED) {
            // termination block received
            throw new GeneralSecurityException("Termination block in Session Request");
        }
        if (_timeReceived == 0)
            throw new GeneralSecurityException("No DateTime block in Session Request");
        // _nextSend is now(), from packetReceived()
        _rtt = (int) (_nextSend - _lastSend);
        _skew = (_nextSend - _timeReceived) - (_rtt / 2);
        if (_skew > MAX_SKEW || _skew < 0 - MAX_SKEW) {
            // send another retry with termination
            UDPPacket retry = _transport.getBuilder2().buildRetryPacket(this, SSU2Util.REASON_SKEW);
            _transport.send(retry);
            throw new GeneralSecurityException("Max skew of 2m exceeded (" + _skew + "ms) in Session Request");
        }
        _sendHeaderEncryptKey2 = SSU2Util.hkdf(_context, _handshakeState.getChainingKey(), "SessCreateHeader");
        _currentState = InboundState.IB_STATE_REQUEST_RECEIVED;
    }

    /**
     * <p>Receive the last messages in the handshake, and create the PeerState.
     * If the message is fragmented, store the data for reassembly and return,
     * unless this was the last one.
     * <p>
     * Exceptions thrown from here are fatal.
     *
     * @param packet the SessionConfirmed message, header encryption removed
     * @return the new PeerState2 if are done, may also be retrieved from {@link #getPeerState()},
     *         or null if more fragments to go
     */
    public synchronized PeerState2 receiveSessionConfirmed(UDPPacket packet) {
        try {
            return locked_receiveSessionConfirmed(packet);
        } catch (GeneralSecurityException gse) {
            fail();
            throw new RuntimeException(gse);
        } catch (RuntimeException re) {
            // HandshakeState throws IllegalStateException when state is FAILED,
            // IllegalArgumentException for low-order/invalid Curve25519 keys, etc.
            long now = _context.clock().now();
            if (_log.shouldWarn() && EstablishmentManager.shouldLogCorruptConfirm(now)) {
                // The reason matters: an already-FAILED state is an ordinary race with a
                // peer that gave up on us first, while a key or payload rejection is a
                // real protocol failure. They were indistinguishable in the log.
                long suppressed = EstablishmentManager.takeCorruptConfirmSuppressed();
                // The state we were in is the reason a confirmation is corrupt, so
                // it goes after the arrow, and the peer and the root cause are packed
                // onto that line while they fit, the overflow on a continuation beside
                // the count of lines this throttle already swallowed.
                _log.warn(EstablishmentManager.corruptConfirmRow(
                          "Rejected while " + stateWords(_currentState),
                          Log.suppressedTally(suppressed),
                          "Peer: " + Addresses.toString(_aliceIP, _alicePort),
                          "Reason: " + EstablishmentManager.corruptConfirmReason(re)));
            }
            // No bad-packet strike here. The exception is rethrown below and
            // EstablishmentManager.receiveSessionConfirmed() strikes for every
            // failure out of this method, including this one, against the same
            // bare address - striking here as well charged two strikes per
            // corrupt packet and halved the blocklist threshold it is tuned to.
            fail();
            throw re;
        }
    }

    /**
     * <p>Process SessionConfirmed and create the peer state, with the lock held.
     *
     * @param packet the SessionConfirmed packet from the peer
     * @return the newly created peer state for the established session
     * @throws GeneralSecurityException if the state is wrong for a confirmation,
     *                                  the source address does not match, or decrypting or
     *                                  validating the confirmation fails
     * @since 0.9.56
     */
    private PeerState2 locked_receiveSessionConfirmed(UDPPacket packet) throws GeneralSecurityException {
        if (_currentState != InboundState.IB_STATE_CREATED_SENT &&
            _currentState != InboundState.IB_STATE_CONFIRMED_PARTIALLY) {
            throw new GeneralSecurityException("BAD state for SessionConfirmed: " + _currentState);
        }
        DatagramPacket pkt = packet.getPacket();
        SocketAddress from = pkt.getSocketAddress();
        if (!from.equals(_aliceSocketAddress)) {
            throw new GeneralSecurityException("Address mismatch -> Request: " + addressText(_aliceSocketAddress) +
                                               " Confirmed: " + addressText(from));
        }

        int off = pkt.getOffset();
        int len = pkt.getLength();
        byte[] data = pkt.getData();
        long rid = DataHelper.fromLong8(data, off);
        if (rid != _rcvConnID) {
            throw new GeneralSecurityException(SSU2Util.idMismatch("Connection ID", _rcvConnID, rid) +
                                                                       " in the confirmation");
        }

        byte fragbyte = data[off + SHORT_HEADER_FLAGS_OFFSET];
        int frag = (fragbyte >> 4) & 0x0f;
        // allow both 0/0 (development) and 0/1 to indicate sole fragment
        int totalfrag = fragbyte & 0x0f;
        if (totalfrag > 0 && frag > totalfrag - 1) {
            throw new GeneralSecurityException("BAD SessionConfirmed fragment [" + frag + " / " + totalfrag + "]");
        }
        if (totalfrag > 1) {
            // Fragment processing. Save fragment.
            // If we have all fragments, reassemble and continue,
            // else return to await more.
            if (_sessConfFragments == null) {
                _sessConfFragments = new byte[totalfrag][];
                // change state so we will no longer retransmit session created
                _currentState = InboundState.IB_STATE_CONFIRMED_PARTIALLY;
                _sessCrForReTX = null;
                // force past expiration, we don't have anything to send until we have everything
                _nextSend = _lastSend + 60*1000L;
            } else {
                if (_sessConfFragments.length != totalfrag) // total frag changed
                    throw new GeneralSecurityException("BAD SessionConfirmed fragment [" + frag + " / " + totalfrag + "]");
                if (_sessConfFragments[frag] != null) {
                    if (_log.shouldInfo())
                        _log.info("[SSU] Received duplicate SessionConfirmed fragment -> Ignoring it" +
                                  " * Fragment: " + frag + " * From: " + peerAddress());
                    // there is no facility to ack individual fragments
                    //packetReceived();
                    return null;
                }
            }
            if (_log.shouldInfo()) {
                _log.info("[SSU] Received SessionConfirmed fragment " + frag + '/' + totalfrag + " from " +
                          peerAddress() + " -> Size: " + len + "B");
            }
            byte[] fragdata;
            if (frag == 0) {
                // preserve header
                fragdata = new byte[len];
                System.arraycopy(data, off, fragdata, 0, len);
            } else {
                // discard header
                len -= SHORT_HEADER_SIZE;
                fragdata = new byte[len];
                System.arraycopy(data, off + SHORT_HEADER_SIZE, fragdata, 0, len);
            }
            _sessConfFragments[frag] = fragdata;
            int totalsize = 0;
            for (int i = 0; i < totalfrag; i++) {
                if (_sessConfFragments[i] == null) {
                    // No row here - the row above already gives this fragment's
                    // index and the total, so how many are left is one subtraction.
                    // there is no facility to ack individual fragments
                    //packetReceived();
                    return null;
                }
                totalsize += _sessConfFragments[i].length;
            }
            // we have all the fragments
            // make a jumbo packet and process it through noise
            len = totalsize;
            off = 0;
            data = new byte[len];
            int joff = 0;
            for (int i = 0; i < totalfrag; i++) {
                byte[] f = _sessConfFragments[i];
                System.arraycopy(f, 0, data, joff, f.length);
                joff += f.length;
            }
            if (_log.shouldInfo())
                _log.info("[SSU] All " + totalfrag + " SessionConfirmed fragments received from " +
                          peerAddress() + " -> Total length: " + totalsize + "B");
        }
        _handshakeState.mixHash(data, off, SHORT_HEADER_SIZE);

        // decrypt in-place
        try {
            _handshakeState.readMessage(data, off + SHORT_HEADER_SIZE, len - SHORT_HEADER_SIZE, data, off + SHORT_HEADER_SIZE);
        } catch (GeneralSecurityException gse) {
            if (_log.shouldDebug())
                _log.debug("[SSU] SessionConfirmed error -> State at failure: " + _handshakeState + '\n' + net.i2p.util.HexDump.dump(data, off, len), gse);
            throw gse;
        }

        processPayload(data, off + SHORT_HEADER_SIZE, len - (SHORT_HEADER_SIZE + KEY_LEN + MAC_LEN + MAC_LEN), false);
        packetReceived();
        if (_currentState == InboundState.IB_STATE_FAILED) {
            // termination block received
            throw new GeneralSecurityException("Termination block in SessionConfirmed");
        }
        _sessCrForReTX = null;

        if (_receivedConfirmedIdentity == null)
            throw new GeneralSecurityException("No RouterInfo in SessionConfirmed");

        // createPeerState() called from gotRI()

        _currentState = InboundState.IB_STATE_CONFIRMED_COMPLETELY;
        return _pstate;
    }

    /**
     * <p>Creates the PeerState and stores in _pstate.
     * Called from {@link #gotRI(RouterInfo, boolean, boolean)} so that we can pass any I2NP messages
     * or fragments immediately to the PeerState.
     */
    private void createPeerState() {
        // split()
        // The CipherStates are from d_ab/d_ba,
        // not from k_ab/k_ba, so there's no use for
        // HandshakeState.split()
        byte[] ckd = _handshakeState.getChainingKey();
        byte[] k_ab = new byte[32];
        byte[] k_ba = new byte[32];
        HKDF hkdf = new HKDF(_context);
        hkdf.calculate(ckd, ZEROLEN, k_ab, k_ba, 0);
        // generate keys
        byte[] d_ab = new byte[32];
        byte[] h_ab = new byte[32];
        byte[] d_ba = new byte[32];
        byte[] h_ba = new byte[32];
        hkdf.calculate(k_ab, ZEROLEN, INFO_DATA, d_ab, h_ab, 0);
        hkdf.calculate(k_ba, ZEROLEN, INFO_DATA, d_ba, h_ba, 0);
        ChaChaPolyCipherState sender = new ChaChaPolyCipherState();
        sender.initializeKey(d_ba, 0);
        ChaChaPolyCipherState rcvr = new ChaChaPolyCipherState();
        rcvr.initializeKey(d_ab, 0);
        Arrays.fill(ckd, (byte) 0);
        Arrays.fill(k_ab, (byte) 0);
        Arrays.fill(k_ba, (byte) 0);
        Arrays.fill(d_ab, (byte) 0);
        Arrays.fill(d_ba, (byte) 0);
        _handshakeState.destroy();
        if (_createdSentCount == 1)
            _rtt = (int) ( _context.clock().now() - _lastSend );
        _pstate = new PeerState2(_context, _transport, _aliceSocketAddress,
                                 _receivedConfirmedIdentity.calculateHash(),
                                 true, _rtt, sender, rcvr,
                                 _sendConnID, _rcvConnID,
                                 _sendHeaderEncryptKey1, h_ba, h_ab);
        // PS2.super adds CLOCK_SKEW_FUDGE that doesn't apply here
        _pstate.adjustClockSkew(_skew - (_rtt / 2) - PeerState.getClockSkewFudge());
        _pstate.setHisMTU(_mtu);
        // set our address. _bobIP and _bobPort in super are not set for SSU2
        boolean isIPv6 = _aliceIP.length == 16;
        RouterAddress ra = _transport.getCurrentExternalAddress(isIPv6);
        if (ra != null)
            _pstate.setOurAddress(ra.getIP(), ra.getPort());
        if (_introductionRequested) {
            long tag = 1 + _context.random().nextLong(EstablishmentManager.MAX_TAG_VALUE);
            setSentRelayTag(tag);
            _pstate.setWeRelayToThemAs(tag);
        }
        _pstate.sendAck0();
    }

    /**
     * <p>Creates a PeerStateDestroyed after msg 3 failure,
     * so we can send a termination and deal with subsequent in-session messages.
     *
     * @param reason the SSU2 termination reason code recorded in the destroyed state
     * @return the destroyed peer state holding the session's chaining keys
     * @since 0.9.57
     */
    private PeerStateDestroyed createPeerStateDestroyed(int reason) {
        byte[] ckd = _handshakeState.getChainingKey();
        byte[] k_ab = new byte[32];
        byte[] k_ba = new byte[32];
        HKDF hkdf = new HKDF(_context);
        hkdf.calculate(ckd, ZEROLEN, k_ab, k_ba, 0);
        byte[] d_ab = new byte[32];
        byte[] h_ab = new byte[32];
        byte[] d_ba = new byte[32];
        byte[] h_ba = new byte[32];
        hkdf.calculate(k_ab, ZEROLEN, INFO_DATA, d_ab, h_ab, 0);
        hkdf.calculate(k_ba, ZEROLEN, INFO_DATA, d_ba, h_ba, 0);
        ChaChaPolyCipherState sender = new ChaChaPolyCipherState();
        sender.initializeKey(d_ba, 0);
        ChaChaPolyCipherState rcvr = new ChaChaPolyCipherState();
        rcvr.initializeKey(d_ab, 0);
        _handshakeState.destroy();
        return new PeerStateDestroyed(_context, _transport, _remoteHostId,
                                      _sendConnID, _rcvConnID, sender, rcvr,
                                      _sendHeaderEncryptKey1, h_ba, h_ab, reason);
    }

    /**
     * <p>Note that we just sent the SessionCreated packet,
     * and save it for retransmission.
     * @param pkt the SessionCreated datagram that was just sent, saved for retransmission
     */
    public synchronized void createdPacketSent(DatagramPacket pkt) {
        if (_sessCrForReTX == null) {
            // store pkt for retx
            byte[] data = pkt.getData();
            int off = pkt.getOffset();
            int len = pkt.getLength();
            _sessCrForReTX = new byte[len];
            System.arraycopy(data, off, _sessCrForReTX, 0, len);
        }
        createdPacketSent();
    }

    /**
     * <p>
     * The retransmitted SessionCreated packet, or null if not sent or already got the session confirmed.
     * @return null if not sent or already got the session confirmed
     */
    public synchronized UDPPacket getRetransmitSessionCreatedPacket() {
        if (_sessCrForReTX == null)
            return null;
        if (_log.shouldInfo())
            _log.info("[SSU] Retransmitting SessionCreated to " + peerAddress());
        UDPPacket packet = UDPPacket.acquire(_context, false);
        DatagramPacket pkt = packet.getPacket();
        byte[] data = pkt.getData();
        int off = pkt.getOffset();
        System.arraycopy(_sessCrForReTX, 0, data, off, _sessCrForReTX.length);
        pkt.setLength(_sessCrForReTX.length);
        pkt.setSocketAddress(_aliceSocketAddress);
        packet.setMessageType(PacketBuilder2.TYPE_CONF);
        packet.setPriority(PacketBuilder2.PRIORITY_HIGH);
        createdPacketSent();
        return packet;
    }

    /**
     * <p>The completed PeerState, or null if we have not received the session confirmed.
     * @return null if we have not received the session confirmed
     */
    public synchronized PeerState2 getPeerState() {
        if (_pstate != null) {
            _currentState = InboundState.IB_STATE_COMPLETE;
            if (_queuedDataPackets != null) {
                if (!_queuedDataPackets.isEmpty() && _log.shouldInfo())
                    _log.info("[SSU] Passing queued data packets to the new peer state -> Packets: " +
                              _queuedDataPackets.size() + " * Peer: " + peerAddress());
                for (UDPPacket packet : _queuedDataPackets) {
                    _pstate.receivePacket(packet);
                    packet.release();
                }
                _queuedDataPackets.clear();
            }
        }
        return _pstate;
    }

    /**
     * <p>Queue a data packet received before the session completed.
     * @param packet with header still encrypted
     */
    public synchronized void queuePossibleDataPacket(UDPPacket packet) {
        if (_currentState == InboundState.IB_STATE_FAILED)
            return;
        if (_pstate == null) {
            // case 1, race or out-of-order, queue until we have the peerstate
            if (_queuedDataPackets == null) {
                _queuedDataPackets = new ArrayList<>(4);
            } else if (_queuedDataPackets.size() >= 10) {
                if (_log.shouldInfo())
                    _log.info("[SSU] Too many data packets queued -> Dropping the one from " + peerAddress());
                return;
            }
            if (_log.shouldInfo())
                _log.info("[SSU] Queueing a data packet from " + peerAddress() + " -> Session not complete yet");
            // have to copy it because PacketHandler will release
            DatagramPacket pkt = packet.getPacket();
            UDPPacket packet2 = UDPPacket.acquire(_context, true);
            DatagramPacket pkt2 = packet2.getPacket();
            System.arraycopy(pkt.getData(), pkt.getOffset(), pkt2.getData(), pkt2.getOffset(), pkt.getLength());
            pkt2.setLength(pkt.getLength());
            pkt2.setSocketAddress(pkt.getSocketAddress());
            _queuedDataPackets.add(packet2);
        } else {
            // case 2, race, decrypt header and pass over
            if (_log.shouldInfo())
                _log.info("[SSU] Passing a data packet to the peer state for " + peerAddress());
            _pstate.receivePacket(packet);
        }
    }

    /**
     * <p>The peer's address as a log line reads it: {@code host:port}, with no
     * leading slash and no brackets around an IPv6 host. Rows that already name
     * the message and its size use this instead of {@link #toShortString()} to
     * stay inside the line limit.
     *
     * @return the address in words, never null
     * @since 0.9.72+
     */
    String peerAddress() {
        return Addresses.toString(_aliceIP, _alicePort);
    }

    /**
     * <p>The row for an SSU2 handshake packet that arrived when the handshake was
     * nowhere near the stage that accepts one.
     * <p>The packet names the finding, so it belongs in the subject, and the arrow has to
     * say why the packet was dropped: the old row read "Received a request -&gt; Ignoring
     * it", a bare gerund that said nothing about which packet or what was wrong with the
     * timing, and put the packet type on the second line where the reader had to go
     * looking for it. 14 of these rows landed in a 21-minute window on a live router.
     * <p>The stage itself is not in the subject - the packet may have arrived too early or
     * too late - so {@link #toShortString()} carries it beside the peer.
     *
     * @param packetType the packet's header type in words, from
     *                   {@link SSU2Util#headerTypeLabel(int)}
     * @param peer the peer and the stage this state is at, as {@link #toShortString()}
     * @return the row on two lines - the finding, then the peer and the stage
     * @since 0.9.72+
     */
    static String lateRequestRow(String packetType, String peer) {
        return "[SSU] Ignoring a " + packetType +
               " -> Received at the wrong handshake stage\n* " + peer;
    }

    /**
     * <p>Compact one-line establish-state identifier for log output: the peer's
     * address under its own key, then the current state. No lifetime or IDs, no
     * newlines.
     * <p>Every segment carries a key, so the block can be appended to a row that
     * already has values beside it without an unlabelled address reading as
     * part of the sentence before it.
     *
     * @return {@code "Peer: host:port * State: words"}, on one line
     * @since 0.9.71+
     */
    String toShortString() {
        return "Peer: " + peerAddress() + " * State: " + Log.capitalized(stateWords(_currentState));
    }

    /**
     * <p>The peer, and the handshake stage only where the stage says something the row
     * does not already say.
     *
     * @return {@code "Peer: host:port"}, with the stage segment added where
     *         {@link #stageSegment(InboundEstablishState.InboundState)} has something to
     *         contribute
     * @since 0.9.72+
     */
    String peerAndStage() {
        return peerAndStage(_currentState);
    }

    /**
     * <p>The peer, with the stage segment for a stage captured before the handshake was
     * torn down.
     * <p>A rejection handler calls {@link #fail()} before the row is written, so the current
     * stage is the failed one for every rejection and the stage the packet actually arrived
     * in - the only one the row can report - has to be handed in from outside.
     *
     * @param stage the stage the handshake had reached when the packet arrived
     * @return {@code "Peer: host:port"}, with the stage segment added where
     *         {@link #stageSegment(InboundEstablishState.InboundState)} has something to
     *         contribute
     * @since 0.9.72+
     */
    String peerAndStage(InboundEstablishState.InboundState stage) {
        return "Peer: " + peerAddress() + stageSegment(stage);
    }

    /**
     * <p>Pure decision: the {@code State:} segment for the stage a SessionConfirmed arrived
     * in, empty for the stages where the stage is not the finding.
     * <p>A refusal row's arrow says the session was rejected, so for a handshake already
     * being torn down the segment reads "State: Already failing the session" - the arrow in
     * other words. 80 rows in one 78-minute window were that pair, with the line naming the
     * fault itself sitting two rows below them. The two stages a SessionConfirmed belongs in
     * buy nothing either: a confirmation that arrived on schedule says only that the
     * handshake was on schedule, and the reason beside the segment is the finding - 190 of
     * the 198 corrupt-confirmation rows on one live router in 3h19m were an address-family
     * fault with a stage named beside them. Every other stage is worth naming, because for
     * those the stage is what made the confirmation corrupt.
     *
     * @param state the stage the handshake had reached when the packet arrived, null when it
     *              is not known
     * @return {@code " * State: words"} with the words capitalized, or an empty string for
     *         the failed stage, the two stages a confirmation belongs in, and an unknown one
     * @since 0.9.72+
     */
    static String stageSegment(InboundEstablishState.InboundState state) {
        InboundEstablishState.InboundState sent = InboundEstablishState.InboundState.IB_STATE_CREATED_SENT;
        InboundEstablishState.InboundState partial =
            InboundEstablishState.InboundState.IB_STATE_CONFIRMED_PARTIALLY;
        return state == null || state == InboundEstablishState.InboundState.IB_STATE_FAILED ||
               state == sent || state == partial
               ? ""
               : " * State: " + Log.capitalized(stateWords(state));
    }

    /**
     * <p>A socket address in the form a log line or an exception message can be
     * read with: {@code host:port}, with no leading slash.
     * <p>{@code InetSocketAddress.toString()} renders as
     * {@code /127.0.0.1:7654} - Java's own notation, with a slash that means
     * nothing here, and an IPv6 host wrapped in brackets the console linkifier
     * would read as a hash.
     *
     * @param addr the address to name, may be null
     * @return the address in words, never null
     * @since 0.9.72+
     */
    static String addressText(SocketAddress addr) {
        if (addr instanceof InetSocketAddress) {
            InetSocketAddress isa = (InetSocketAddress) addr;
            return Addresses.toString(isa.getAddress().getAddress()) + ':' + isa.getPort();
        }
        return String.valueOf(addr);
    }

    /**
     * <p>A string summary of this state.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(128);
        buf.append("InboundEstablishState ").append(peerAddress());
        if (_log.shouldDebug()) {
            buf.append("\n* Lifetime: ").append(DataHelper.formatDuration(getLifetime()));
            buf.append(" * Receive ID: ").append(_rcvConnID);
            buf.append(" * Send ID: ").append(_sendConnID);
            buf.append(" * Token: ").append(_token);
            if (_sentRelayTag > 0)
                buf.append(" * RelayTag: ").append(_sentRelayTag);
            buf.append(" * State: ").append(Log.capitalized(stateWords(_currentState)));
        }
        return buf.toString();
    }

    /**
     * <p>For throwing out of gotRI().
     * @since 0.9.57
     */
    static class RIException extends DataFormatException {
        /** <p>Reason code for rejecting the handshake. */
        private final int rsn;
        /**
         * <p>Creates the RI exception.
         * <p>
         * Every rejection here is raised while handling a packet from a peer that
         * has not proved itself yet, the message names the reason, and the catch
         * site answers with a SessionDestroy carrying {@link #getReason()}, so the
         * stack trace this exception would capture is a walk of the establish job's
         * frames on every attempt. A hostile peer decides how many of them we pay
         * for, so none of them capture one; a cause keeps its own.
         *
         * @param msg the detail message
         * @param reason the reason code reported by {@link #getReason()}
         */
        public RIException(String msg, int reason) {
            super(msg, null, false);
            rsn = reason;
        }
        /**
         * <p>Creates the RI exception wrapping a cause, without a stack trace of its
         * own - see the other constructor.
         *
         * @param msg the detail message
         * @param reason the reason code reported by getReason()
         * @param t the cause of the rejection, keeping its own trace
         */
        public RIException(String msg, int reason, Throwable t) {
            super(msg, t, false);
            rsn = reason;
        }
        /**
         * <p>Read the SessionCreated rejection code carried by this failure.
         * @return the numeric reason code
         */
        public int getReason() {return rsn;}
        /**
         * <p>The detail message with the rejection code beside it, not in front of it.
         * <p>The words are the finding and the number is the grep handle, so the words
         * lead: a reader skimming the log gets "Router is banned [AbC123]" and not
         * "Code 1: Router is banned ...", where the number is noise until they have
         * already read what happened. The code stays in the message for anyone grepping
         * for a specific rejection.
         *
         * @return the underlying message followed by the reason code
         */
        @Override
        public String getMessage() {return super.getMessage() + " (Code: " + rsn + ')';}
    }

}

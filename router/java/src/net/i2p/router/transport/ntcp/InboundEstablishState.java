package net.i2p.router.transport.ntcp;

import static net.i2p.router.transport.ntcp.OutboundNTCP2State.*;

import com.southernstorm.noise.protocol.CipherState;
import com.southernstorm.noise.protocol.CipherStatePair;
import com.southernstorm.noise.protocol.HandshakeState;
import com.southernstorm.noise.protocol.NoiseInit;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import net.i2p.data.Base64;
import net.i2p.data.ByteArray;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.SessionKey;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.I2NPMessageException;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.BanLogger;
import net.i2p.router.Banlist;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.networkdb.kademlia.FloodfillNetworkDatabaseFacade;
import net.i2p.router.transport.TransportImpl;
import net.i2p.util.Addresses;
import net.i2p.util.ByteCache;
import net.i2p.util.Log;
import net.i2p.util.SimpleByteCache;
import net.i2p.util.SystemVersion;
import net.i2p.util.VersionComparator;

/**
 * <p>NTCP 2 inbound connection establishment state machine.
 * Handles the server-side (Bob) of the NTCP 2 handshake process,
 * including cryptographic operations, peer verification, and
 * transition to the data phase.
 * <p>This class manages the complete inbound NTCP 2 connection lifecycle:
 * <ul>
 * <li>Receives and processes Alice's handshake messages (1 and 3)</li>
 * <li>Sends Bob's responses (messages 2 and 4)</li>
 * <li>Performs Noise protocol XK handshake with Elligator2</li>
 * <li>Validates peer RouterInfo and signatures</li>
 * <li>Establishes data phase keys (ChaChaPoly + SipHash)</li>
 * <li>Handles clock skew detection and peer banlisting</li>
 * </ul>
 * <p>State transitions, in the order the handshake walks through them. Each
 * state is named for what has just been read or sent; the drawing also shows
 * the branch a failed first message takes, which waits out a random padding
 * delay before the handshake is dropped.
 * <figure class="diagram">
 * <svg class="dgm" viewBox="0 0 940 330" role="img" aria-labelledby="ib2-states-title ib2-states-desc" xmlns="http://www.w3.org/2000/svg" style="min-width:940px">
 * <title id="ib2-states-title">Inbound NTCP 2 handshake state machine</title>
 * <desc id="ib2-states-desc">The inbound handshake advances from IB_INIT through IB_NTCP2_INIT, IB_NTCP2_GOT_X, IB_NTCP2_GOT_MSG1, IB_NTCP2_GOT_PADDING, IB_NTCP2_SENT_Y and IB_NTCP2_GOT_RI to VERIFIED as each part of the three messages arrives. If the first message fails to decrypt, either reading state moves to IB_NTCP2_READ_RANDOM, which ends in CORRUPT.</desc>
 * <defs>
 * <marker id="ib2-states-head" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse"><path class="dgm-head" d="M 0 0 L 10 5 L 0 10 z"/></marker>
 * </defs>
 * <text class="dgm-heading" x="16" y="29">INBOUND NTCP 2 HANDSHAKE STATES, IN ORDER</text>
 * <g class="dgm-arrow">
 * <line x1="85" y1="75" x2="233" y2="75" marker-end="url(#ib2-states-head)"/>
 * <line x1="347" y1="75" x2="495" y2="75" marker-end="url(#ib2-states-head)"/>
 * <line x1="616" y1="75" x2="764" y2="75" marker-end="url(#ib2-states-head)"/>
 * <path d="M 836 103 L 836 128 L 99 128 L 99 153" marker-end="url(#ib2-states-head)"/>
 * <line x1="182" y1="181" x2="312" y2="181" marker-end="url(#ib2-states-head)"/>
 * <line x1="441" y1="181" x2="571" y2="181" marker-end="url(#ib2-states-head)"/>
 * <line x1="700" y1="181" x2="830" y2="181" marker-end="url(#ib2-states-head)"/>
 * </g>
 * <g class="dgm-arrow dgm-optional">
 * <path d="M 556 103 L 556 221 L 427 221 L 427 253" marker-end="url(#ib2-states-head)"/>
 * <path d="M 908 75 L 923 75 L 923 237 L 492 237 L 492 253" marker-end="url(#ib2-states-head)"/>
 * <line x1="536" y1="281" x2="692" y2="281" marker-end="url(#ib2-states-head)"/>
 * </g>
 * <text class="dgm-label" x="159" y="79" text-anchor="middle">MSG 1 STARTS</text>
 * <text class="dgm-label" x="421" y="79" text-anchor="middle">X READ</text>
 * <text class="dgm-label" x="690" y="79" text-anchor="middle">NOISE PART READ</text>
 * <text class="dgm-label" x="468" y="132" text-anchor="middle">PADDING READ</text>
 * <text class="dgm-label" x="247" y="185" text-anchor="middle">MSG 2 SENT</text>
 * <text class="dgm-label" x="506" y="185" text-anchor="middle">MSG 3 READ</text>
 * <text class="dgm-label" x="765" y="185" text-anchor="middle">SIGNATURE OK</text>
 * <text class="dgm-label" x="535" y="225" text-anchor="middle">DECRYPT FAIL</text>
 * <text class="dgm-label" x="788" y="241" text-anchor="middle">DECRYPT FAIL</text>
 * <text class="dgm-label" x="614" y="285" text-anchor="middle">GIVES UP</text>
 * <rect class="dgm-node" x="16" y="47" width="69" height="56" rx="6"/>
 * <text class="dgm-name" x="51" y="79" text-anchor="middle">IB_INIT</text>
 * <rect class="dgm-node" x="233" y="47" width="114" height="56" rx="6"/>
 * <text class="dgm-name" x="290" y="79" text-anchor="middle">IB_NTCP2_INIT</text>
 * <rect class="dgm-node" x="495" y="47" width="121" height="56" rx="6"/>
 * <text class="dgm-name" x="556" y="79" text-anchor="middle">IB_NTCP2_GOT_X</text>
 * <rect class="dgm-node" x="764" y="47" width="144" height="56" rx="6"/>
 * <text class="dgm-name" x="836" y="79" text-anchor="middle">IB_NTCP2_GOT_MSG1</text>
 * <rect class="dgm-node" x="16" y="153" width="166" height="56" rx="6"/>
 * <text class="dgm-name" x="99" y="185" text-anchor="middle">IB_NTCP2_GOT_PADDING</text>
 * <rect class="dgm-node" x="312" y="153" width="129" height="56" rx="6"/>
 * <text class="dgm-name" x="377" y="185" text-anchor="middle">IB_NTCP2_SENT_Y</text>
 * <rect class="dgm-node" x="571" y="153" width="129" height="56" rx="6"/>
 * <text class="dgm-name" x="636" y="185" text-anchor="middle">IB_NTCP2_GOT_RI</text>
 * <rect class="dgm-focal" x="830" y="153" width="76" height="56" rx="6"/>
 * <text class="dgm-name" x="868" y="185" text-anchor="middle">VERIFIED</text>
 * <rect class="dgm-node" x="370" y="253" width="166" height="56" rx="6"/>
 * <text class="dgm-name" x="453" y="285" text-anchor="middle">IB_NTCP2_READ_RANDOM</text>
 * <rect class="dgm-store" x="692" y="253" width="69" height="56" rx="6"/>
 * <text class="dgm-name" x="727" y="285" text-anchor="middle">CORRUPT</text>
 * </svg>
 * </figure>
 * <p>Threading: All methods are synchronized. Caller must hold locks when
 * invoking methods that modify state.
 *
 * @since 0.9.35 pulled out of EstablishState
 */
class InboundEstablishState extends EstablishBase implements NTCP2Payload.PayloadCallback {

    /** <p>Alice's RouterIdentity, set after {@link #gotRI(RouterInfo, boolean, boolean)} validation succeeds. */
    private RouterIdentity _aliceIdent; // NOSONAR S1450: set and read in gotRI()
    /** <p>Flag to ensure {@link #releaseBufs(boolean)} is called only once. */
    private volatile boolean _released;

    /** <p>Noise protocol handshake state for XK pattern. */
    private HandshakeState _handshakeState;
    /** <p>Length of padding specified in message 1 options, used for probing resistance. */
    private int _padlen1;
    /** <p>Length of message 3 part 2 (RI + signature). */
    private int _msg3p2len;
    /** <p>Reason code for handshake failure; negative means success, non-negative is failure reason. */
    private int _msg3p2FailReason = -1;
    /** <p>Temporary buffer for receiving message 3. */
    private ByteArray _msg3tmp;
    /** <p>Cached payload buffer for message 3 processing to reduce pool overhead. */
    private ByteArray _payloadTmp;
    /** <p>Alice's negotiated options from message 3. */
    private NTCP2Options _hisPadding;
    /** <p>NTCP version in use, 2 until the hello says otherwise. */
    private int _version = 2;

    /** <p>Buffer size for reading data phase packets (16 KB), same as I2PTunnelRunner. */
    private static final int BUFFER_SIZE = 16*1024;
    /** <p>Maximum number of read buffers to cache (32 on slow devices, 64 otherwise). */
    private static final int MAX_DATA_READ_BUFS = SystemVersion.isSlow() ? 32 : 64;
    /** <p>Cache for read buffers. */
    private static final ByteCache _dataReadBufs = ByteCache.getInstance(MAX_DATA_READ_BUFS, BUFFER_SIZE);

    /** <p>Maximum padding for probing resistance strategy (128 bytes). */
    private static final int PADDING1_FAIL_MAX = 128;
    /** <p>Minimum RouterInfo size: DSA signature (40) + overhead (8+1+1+2+387). */
    private static final int RI_MIN = 387 + 8 + 1 + 1 + 2 + 40;
    /** <p>Minimum message 3 part 2 size: header (1+2+1) + RI_MIN + MAC (16). */
    private static final int MSG3P2_MIN = 1 + 2 + 1 + RI_MIN + MAC_SIZE;
    /** <p>Maximum message 3 part 2 size (6000 bytes, less than full buffer). */
    private static final int MSG3P2_MAX = 6000;

    /** <p>The set of states that are part of NTCP 2 protocol processing. */
    private static final Set<State> STATES_NTCP2 =
        EnumSet.of(State.IB_NTCP2_INIT, State.IB_NTCP2_GOT_X, State.IB_NTCP2_GOT_MSG1, State.IB_NTCP2_GOT_PADDING,
                   State.IB_NTCP2_SENT_Y, State.IB_NTCP2_GOT_RI, State.IB_NTCP2_READ_RANDOM);

    /** <p>Logs and times the bans this peer earns. */
    private final BanLogger _banLogger;

    /**
     * <p>Creates a new InboundEstablishState for the given context, transport, and connection.
     *
     * @param ctx the router context
     * @param transport the NTCP transport
     * @param con the NTCP connection
     */
    public InboundEstablishState(RouterContext ctx, NTCPTransport transport, NTCPConnection con) {
        super(ctx, transport, con);
        _state = State.IB_INIT;
        _prevEncrypted = SimpleByteCache.acquire(AES_SIZE);
        _payloadTmp = null; // Will be acquired when needed
        _banLogger = BanLogger.get(ctx);
    }

    /**
     * <p>Entry point for receiving data on an inbound NTCP connection.
     * Parses the contents of the buffer as part of the handshake.
     * <p>Delegates to {@link #receiveInbound} for actual processing.
     * All data is copied out of the buffer as {@link net.i2p.router.transport.ntcp.Reader#processRead}
     * will return it to the pool.
     * <p>If there are additional data in the buffer after the handshake is complete,
     * this EstablishState is responsible for passing it to NTCPConnection.
     *
     * @param src the ByteBuffer containing received data; caller must not modify position
     */
    @Override
    public synchronized void receive(ByteBuffer src) {
        super.receive(src);
        if (!src.hasRemaining()) {return;} // nothing to receive
        receiveInbound(src);
    }

    /**
     * <p>Receives bytes as part of an inbound connection (Bob's perspective).
     * <p>This method dispatches to the appropriate handler based on state:
     * <ul>
     * <li>{@link State#IB_INIT}: Waits for sufficient data to determine NTCP version</li>
     * <li>{@link #STATES_NTCP2}: Delegates to receiveInboundNTCP2()</li>
     * </ul>
     * <p>For NTCP 2, this method receives messages 1 and 3 from Alice,
     * and sends messages 2 and 4 in response.
     * <p>All data must be copied out of the buffer as {@link net.i2p.router.transport.ntcp.Reader#processRead}
     * will return it to the pool.
     *
     * @param src the ByteBuffer containing received data; data is copied out
     */
    private void receiveInbound(ByteBuffer src) {
        // first 32 bytes

        if (_state == State.IB_INIT && src.hasRemaining()) {
            int remaining = src.remaining();
            if (remaining + _received < KEY_SIZE) {
                // Less than 32 total received, so we defer the X decode.
                // Buffer in _X.
                // Stay in the IB_INIT state, and wait for more data.
                src.get(_X, _received, remaining);
                _received += remaining;
                if (_log.shouldDebug()) {
                    // A first read shorter than the 32-byte X key is how TCP delivers a
                    // handshake split across segments, not a failure: the bytes are
                    // buffered, the state stays where it is, and the decode runs when
                    // the rest arrives. The rest of message 1 arriving in pieces - the
                    // branch below - has always been a debug line; this one was a WARN.
                    _log.debug(partialMsg1Row(_received, MSG1_SIZE, toString()));
                }
                return;
            }
            changeState(State.IB_NTCP2_INIT);
            decodeInboundNTCP2X(src);
        }

        // remainder of message except padding
        if (_state == State.IB_NTCP2_GOT_X && src.hasRemaining()) {
            int remaining = src.remaining();
            // Message 1 is X (32) + options (16) + options MAC (16), plus the
            // PQ frame (PQ MAC + encapsulation key) for versions 3-5: 1264
            // bytes for MLKEM-768, with exactly two AEAD tags, the PQ frame and
            // the options. Counting a third MAC here would make readMessage
            // swallow padding bytes as part of the options block and the tag
            // check would then fail.
            int sz = msg1Size(_version);
            if (remaining + _received < sz) {
                // Less than full message 1 received, so we defer the handling.
                // Buffer in _X.
                // Stay in the IB_NTCP2_GOT_X state, and wait for more data.
                src.get(_X, _received, remaining);
                _received += remaining;
                if (_log.shouldDebug())
                    _log.debug("Short buffer -> Received " + _received + " bytes, remaining " +
                               remaining + " * " + this);
                return;
            }
        }

        // full message and optional padding
        if (STATES_NTCP2.contains(_state)) {
            receiveInboundNTCP2(src); // releaseBufs() will return the unused DH
}
     }

    /**
     * <p>Decodes the first 32 bytes (X) from the inbound NTCP2 message 1.
     * Performs replay check, decryption, zero-key check, and MSB-based version detection.
     *
     * @param src the inbound data buffer to read X from
     * @since 0.9.69 split out from below
     */
    private synchronized void decodeInboundNTCP2X(ByteBuffer src) {
        if (_state == State.IB_NTCP2_INIT && src.hasRemaining()) {
            int toGet = Math.min(src.remaining(), KEY_SIZE - _received);
            src.get(_X, _received, toGet);
            _received += toGet;
            changeState(State.IB_NTCP2_GOT_X);
            if (!_transport.isHXHIValid(_X)) {
                _context.statManager().addRateData("ntcp.replayHXxorBIH", 1);
                delayMsg1Failure(src, "Replay msg 1, eX = " + Base64.encode(_X, 0, KEY_SIZE), null);
                return;
            }

            Hash h = _context.routerHash();
            SessionKey bobHash = new SessionKey(h.getData());
            System.arraycopy(_X, KEY_SIZE - IV_SIZE, _prevEncrypted, 0, IV_SIZE);
            _context.aes().decrypt(_X, 0, _X, 0, bobHash, _transport.getNTCP2StaticIV(), KEY_SIZE);
            if (DataHelper.eqCT(_X, 0, ZEROKEY, 0, KEY_SIZE)) {
                delayMsg1Failure(src, "Bad msg 1, X = 0", null);
                return;
            }
            if ((_X[KEY_SIZE - 1] & 0x80) != 0) {
                if (NTCPTransport.PQ_INT_VERSION < 3) {
                    // She asked for a PQ handshake and we have PQ disabled, so
                    // there is no version to continue with. Fail cleanly rather
                    // than carrying version 0 into the message 1 parse.
                    fail("PQ handshake requested but PQ is disabled");
                    return;
                }
                _version = NTCPTransport.PQ_INT_VERSION;
                _X[KEY_SIZE - 1] &= (byte) 0x7f;
            }
            _con.setVersion(_version);
        }
    }

    /**
     * <p>Rejects a message 1 the way a good one is read, for probing resistance: the
     * connection stays open until a random number of further bytes arrive, and only
     * then fails. A prober that watches the connection close the instant its prefix
     * is rejected learns that it reached an NTCP2 listener, and which rejection it
     * hit - the replay check, the zero-key check and the Noise read all used to
     * answer at a different moment.
     * <p>
     * The budget is spent on what the buffer already holds: those bytes are taken out
     * of it here and counted once, so the peer is owed only the rest, and a flood
     * coalesced with the prefix cannot be counted again by the drain. Nothing else is
     * done here: the IP blocking and the banlist tracking belong to the
     * authentication-failure path alone, which is the only rejection that has
     * proved something about who is on the other end.
     *
     * @param src the buffer being read; what it holds is consumed and counted
     * @param reason the failure text, kept by {@link #getFailReason}
     * @param e the exception behind the rejection, null for a check that simply failed
     * @return true if the failure is now waiting for more bytes, false if it failed here
     * @since 0.9.72+
     */
    private boolean delayMsg1Failure(ByteBuffer src, String reason, Exception e) {
        int budget = _context.random().nextInt(PADDING1_FAIL_MAX);
        int consumed = Math.min(src.remaining(), budget);
        src.position(src.position() + consumed);
        _padlen1 = budget - consumed;
        _received = 0;
        if (_padlen1 > 0) {
            changeState(State.IB_NTCP2_READ_RANDOM);
            return true;
        }
        fail(reason, e);
        return false;
    }

    /**
     * <p>The peer's address as text, for the probe and invalid-encryption warnings.
     *
     * @return the dotted-quad or IPv6 text form, or "unknown" if the connection has no address
     * @since 0.9.72+
     */
    private String remoteIPString() {
        byte[] ip = _con.getRemoteIP();
        if (ip == null) {return "unknown";}
        try {
            return InetAddress.getByAddress(ip).getHostAddress();
        } catch (UnknownHostException uhe) {
            return "unknown";
        }
    }

    /**
     * <p>Validates an inbound peer's identity and eligibility for connection.
     * <p>Performs the following checks after receiving Alice's RouterIdentity in message 3:
     * <ul>
     * <li>Banlist checks (permanent, hostile, temporary)</li>
     * <li>IP address recording for banlisted peers</li>
     * <li>Clock skew validation and adjustment</li>
     * <li>Clock update (desperate one-time adjustment)</li>
     * </ul>
     * <p>Side effects:
     * <ul>
     * <li>Sets _msg3p2FailReason when returning false</li>
     * <li>May blocklist the peer's IP address</li>
     * <li>May update the router's clock offset</li>
     * </ul>
     *
     * @param aliceHash the hash of Alice's RouterIdentity to validate
     * @return true if the peer is valid and connection should proceed;
     *         false if validation failed (caller should return immediately)
     * @since 0.9.36 pulled out of {@link #verifyInbound(Hash)}
     */
    private boolean verifyInbound(Hash aliceHash) {
        // get inet-addr
        byte[] ip = _con.getRemoteIP();
        if (_context.banlist().isBanlistedForever(aliceHash)) {
            // Already banned - don't log warning (just drop connection silently)
            if (ip != null) {_context.blocklist().add(ip);}
            _msg3p2FailReason = NTCPConnection.REASON_BANNED;
            return false;
        } else if (_context.banlist().isBanlistedHostile(aliceHash) || _context.banlist().isBanlisted(aliceHash)) {
            _context.commSystem().mayDisconnect(aliceHash);
            // Already banned - don't log info (just skip validation silently)
            _msg3p2FailReason = NTCPConnection.REASON_BANNED;
            return false;
        }

        if (ip != null) {_transport.setIP(aliceHash, ip);}
        if (_log.shouldDebug()) {_log.debug(prefix() + "Verification successful");}

        // Adjust skew calculation now that we know RTT
        // rtt from receiving #1 to receiving #3
        long rtt = _context.clock().now() - _con.getCreated();
        _peerSkew -= ((rtt / 2) + 500) / 1000;
        long diff = 1000*Math.abs(_peerSkew);
        boolean skewOK = diff < Router.CLOCK_FUDGE_FACTOR;
        if (skewOK && !_context.clock().getUpdatedSuccessfully()) {
            /*
             * Adjust the clock one time in desperation
             * This isn't very likely, outbound will do it first
             * Don't adjust to large skews inbound.
             * We are Bob, she is Alice, adjust to match Alice
             */
            _context.clock().setOffset(1000 * (0 - _peerSkew), true);
            _peerSkew = 0;
            if (diff != 0) {
                _log.logAlways(Log.WARN, "NTP failure, NTCP adjusted clock by " + DataHelper.formatDuration(diff) +
                                         " -> Source Router [" + aliceHash.toShortBase64() + "]");
            }
        } else if (!skewOK) {
            // Only banlist if we know what time it is
            int port = _con.getRemotePort();
            String ipPort = ip != null ? TransportImpl.formatIPPort(ip, port) : "UNKNOWN";
            _banLogger.logBan(aliceHash, ipPort, "Excessive clock skew: " + DataHelper.formatDuration(diff), 0);
            _context.banlist().banlistRouter(DataHelper.formatDuration(diff), aliceHash,
                                             "" + _x("Excessive clock skew ({0})"));
            _transport.setLastBadSkew(_peerSkew);
            if (_log.shouldWarn()) {
                _log.warn(skewRow("Banning the peer", diff, _peerSkew > 0,
                                  "Peer: [" + aliceHash.toShortBase64() + ']',
                                  "Address: " + ipPort));
            }
            _msg3p2FailReason = NTCPConnection.REASON_SKEW;
            return false;
        } else if (_log.shouldDebug()) {
            _log.debug(prefix() + " -> Clock skew within the limit * " +
                       skewWords(diff, _peerSkew > 0));
        }
        return true;
    }

    /**
     * <p>Validates the network ID from a peer's RouterInfo.
     * <p>NTCP 2 only. This is called when storing the RouterInfo in the network
     * database fails, to validate the network identifier before rejecting the connection.
     * <p>Side effects when returning false:
     * <ul>
     * <li>Sets _msg3p2FailReason to REASON_BANNED</li>
     * <li>Blocklists the peer's IP address</li>
     * <li>Marks the router as unreachable</li>
     * </ul>
     *
     * @param alice the RouterInfo received from Alice
     * @return true if network IDs match; false if they don't
     * @since 0.9.38
     */
    private boolean verifyInboundNetworkID(RouterInfo alice) {
        int aliceID = alice.getNetworkId();
        boolean rv = aliceID == _context.router().getNetworkID();
        if (!rv) {
            Hash aliceHash = alice.getHash();
            if (_log.shouldInfo()) {
                _log.info("[NTCP] Dropping inbound connection for network " + aliceID +
                          " [" + aliceHash.toShortBase64() + "] -> Wrong network identifier");
            }
            // So next time we will not accept the con from this IP, rather than doing the whole handshake
            byte[] ip = _con.getRemoteIP();
            if (ip != null) {_context.blocklist().add(ip);}
            _transport.markUnreachable(aliceHash);
            _msg3p2FailReason = NTCPConnection.REASON_BANNED;
        }
        return rv;
    }

    /**
     * <p>NTCP2 only. State must be one of IB_NTCP2_*.
     * Decoded X must be in _X.
     * Remaining part of msg1 must be in _X or src.
     * Padding if any is still in src and will be read here.
     * <p>
     * Side effect: Sets state to IB_NTCP2_GOT_MSG1, IB_NTCP2_GOT_PADDING, or a failure state.
     * <p>
     * we are Bob, so receive these bytes as part of an inbound connection
     * This method receives messages 1 and 3, and sends message 2.
     * <p>
     * All data must be copied out of the buffer as {@link net.i2p.router.transport.ntcp.Reader#processRead}
     * will return it to the pool.
     *
     * @param src the inbound data buffer holding the rest of message 1 and any padding
     * @since 0.9.36
     */
    private synchronized void receiveInboundNTCP2(ByteBuffer src) {
        if (_state == State.IB_NTCP2_GOT_X && src.hasRemaining()) {
            NoiseInit.PatternID pattern;
            try {
                switch (_version) {
                    case 2:
                        pattern = NoiseInit.PatternID.XK;
                        break;
                    case 3:
                        pattern = NoiseInit.PatternID.XKHFS_512;
                        break;
                    case 4:
                        pattern = NoiseInit.PatternID.XKHFS_768;
                        break;
                    case 5:
                        pattern = NoiseInit.PatternID.XKHFS_1024;
                        break;
                    default:
                        throw new IllegalArgumentException("Bad version " + _version);
                }
                _handshakeState = new HandshakeState(pattern, HandshakeState.RESPONDER, _transport.getXDHFactory());
            } catch (GeneralSecurityException gse) {
                throw new IllegalStateException("Handshake setup failed", gse);
            }
            // use _X for the buffer
            int toGet = Math.min(src.remaining(), msg1Size(_version) - _received);
            src.get(_X, _received, toGet);
            changeState(State.IB_NTCP2_GOT_MSG1);
            _received = 0;
            _handshakeState.getLocalKeyPair().setKeys(_transport.getNTCP2StaticPrivkey(), 0,
                                                      _transport.getNTCP2StaticPubkey(), 0);
            byte[] options = new byte[OPTIONS1_SIZE];
            try {
                _handshakeState.start();
                if (_log.shouldDebug())
                    _log.debug("After start: " + _handshakeState.toString());
                _handshakeState.readMessage(_X, 0, msg1Size(_version), options, 0);
            } catch (GeneralSecurityException gse) {
                // Counted before the drain spends them, since delayMsg1Failure() takes
                // the coalesced bytes out of the buffer.
                int coalesced = src.remaining();
                boolean delayed = delayMsg1Failure(src,
                        msg1FailReason(Base64.encode(_X, 0, KEY_SIZE), coalesced), gse);
                if (delayed) {
                    // Delayed fail for probing resistance - need more bytes before failure
                    if (_log.shouldDebug()) {
                        _log.debug(msg1ProbeRow(Base64.encode(_X, 0, 8), coalesced, _padlen1));
                    } else if (_log.shouldWarn()) {
                        String ip = remoteIPString();
                        _log.warnThrottled("ntcp2-probe",
                                           msg1FailRow("Probable probe", ip, coalesced, _padlen1));
                        // Track probe attempts for repeat offender detection
                        _context.banlist().badPacket(ip, null);
                    }
                } else {
                    // Got all we need, fail now
                    _log.warnThrottled("ntcp2-invalid-enc",
                                       msg1FailRow("Invalid encryption", remoteIPString(),
                                                   coalesced, 0));
                    _transport.getPumper().trackInvalidEncryption(_con.getRemoteIP(), null);
                }
                _transport.getPumper().blockIP(_con.getRemoteIP());
                return;
            } catch (RuntimeException re) {
                fail(msg1FailReason(Base64.encode(_X, 0, KEY_SIZE), src.remaining()), re);
                return;
            }
            if (_log.shouldDebug()) {
                _log.debug("[NTCP] After handshake message #1: " + _handshakeState.toString());
            }
            int v = options[1] & 0xff;
            if (v != NTCPTransport.NTCP2_INT_VERSION) {
                fail("Bad version: " + v);
                return;
            }
            // network ID cross-check, proposal 147, as of 0.9.42
            v = options[0] & 0xff;
            if (v != 0 && v != _context.router().getNetworkID()) {
                byte[] ip = _con.getRemoteIP();
                if (ip != null) {
                    if (_log.shouldInfo()) {
                        _log.info("[NTCP] Dropping inbound connection -> Wrong network identifier from " + Addresses.toString(ip));
                    }
                    _context.blocklist().add(ip);
                }
                fail("Bad network id: " + v);
                return;
            }
            _padlen1 = (int) DataHelper.fromLong(options, 2, 2);
            if (_padlen1 > padding1RecvMax(_version)) {
                // we reuse _X to read the padding, and EstablishBase sizes it for
                // this ceiling, which is i2pd's maxPaddingLength for the version
                fail("Padlen too large: " + _padlen1);
                return;
            }
            _msg3p2len = (int) DataHelper.fromLong(options, 4, 2);
            long tsA = DataHelper.fromLong(options, 8, 4);
            long now = _context.clock().now();
            // Will be adjusted for RTT in verifyInbound()
            _peerSkew = (now - (tsA * 1000) + 500) / 1000;
            if (_peerSkew > MAX_SKEW || _peerSkew < 0 - MAX_SKEW) {
                long diff = 1000*Math.abs(_peerSkew);
                _context.statManager().addRateData("ntcp.invalidInboundSkew", diff);
                _transport.setLastBadSkew(_peerSkew);
                if (_log.shouldWarn())
                    _log.warn(skewRow("Sending our time anyway", diff, _peerSkew > 0,
                                      _con != null ? _con.shortTag() : "no connection"));
                /*
                 * Do them a favor, keep going with msg 2 so they get our timestamp.
                 * They should disconnect after that.
                 *
                 * If they do send a msg 3, verifyInbound() will catch it and will send a
                 * destroy with code 7 and ban the peer for a while.
                 */
            }
            if (_msg3p2len < MSG3P2_MIN || _msg3p2len > MSG3P2_MAX) {
                fail("Bad handshake message #3 (part 2) -> Length (" + _msg3p2len + " bytes)");
                return;
            }
            if (_padlen1 <= 0) {
                // No padding specified, go straight to sending msg 2
                changeState(State.IB_NTCP2_GOT_PADDING);
                prepareOutbound2(); // Write msg 2
                return;
            }
        }

        // Delayed fail for probing resistance
        if (_state == State.IB_NTCP2_READ_RANDOM) {
            if (!src.hasRemaining()) {return;}
            // Take only what the budget still needs, and take it out of the buffer,
            // so a flood coalesced with the prefix is neither counted twice nor left
            // behind for the next read to count.
            int consumed = Math.min(src.remaining(), _padlen1 - _received);
            src.position(src.position() + consumed);
            _received += consumed;
            if (_received < _padlen1) {
                if (_log.shouldWarn()) {
                    _log.warnThrottled("ntcp2-bad-msg1", "[NTCP] Bad handshake message #1 -> Received " +
                              consumed + " bytes * Waiting for " + (_padlen1 - _received) + " more");
                }
            } else {
                fail("Bad handshake message #1 -> Failing after " + consumed + " more bytes");
            }
            return;
        }

        if (_state == State.IB_NTCP2_GOT_MSG1 && src.hasRemaining()) {
            // Skip this if _padlen1 == 0; use _X for the buffer
            int toGet = Math.min(src.remaining(), _padlen1 - _received);
            src.get(_X, _received, toGet);
            _received += toGet;
            if (_received < _padlen1) {return;}
            changeState(State.IB_NTCP2_GOT_PADDING);
            _handshakeState.mixHash(_X, 0, _padlen1);
            if (_log.shouldDebug()) {
                _log.debug("[NTCP] After mixhash padding (" + _padlen1 + " bytes) -> Handshake message #1: " + _handshakeState.toString());
            }
            _received = 0;
            if (src.hasRemaining()) {
                // Inbound conn can never have extra data after msg 1
                fail("Extra data after handshake message #1 (" + src.remaining() + " bytes)");
            } else {prepareOutbound2();} // write msg 2
            return;
        }

        if (_state == State.IB_NTCP2_SENT_Y && src.hasRemaining()) {
            if (!src.hasRemaining()) {return;}
            int msg3tot = MSG3P1_SIZE + _msg3p2len;
            if (_msg3tmp == null) {_msg3tmp = _dataReadBufs.acquire();}
            byte[] tmp = _msg3tmp.getData();
            if (msg3tot > tmp.length) {
                fail("Message #3 too large: " + msg3tot);
                return;
            }
            int toGet = Math.min(src.remaining(), msg3tot - _received);
            src.get(tmp, _received, toGet);
            _received += toGet;
            if (_received < msg3tot) {return;}
            changeState(State.IB_NTCP2_GOT_RI);
            _received = 0;
            if (_payloadTmp == null) {_payloadTmp = _dataReadBufs.acquire();}
            byte[] payload = _payloadTmp.getData();
            try {_handshakeState.readMessage(tmp, 0, msg3tot, payload, 0);}
            catch (GeneralSecurityException gse) {
                // The spec lets Bob read a random number of extra bytes before
                // reporting this, as we already do for message 1 above. We do not:
                // message 3 is the last thing Alice sends, so the wait would be
                // the establish timeout rather than a few bytes, and a peer who
                // cannot open the handshake gets the same close either way.
                fail("Bad handshake message #3, part 1 is:\n" + net.i2p.util.HexDump.dump(tmp, 0, MSG3P1_SIZE), gse);
                return;
            } catch (RuntimeException re) {
                fail("Bad handshake message #3", re);
                return;
            }
            if (_log.shouldDebug()) {
                _log.debug("After handshake message #3: " + _handshakeState.toString());
            }
            try {
                // calls callbacks below
                NTCP2Payload.processPayload(_context, this, payload, 0, _msg3p2len - MAC_SIZE, true);
            } catch (IOException ioe) {
                if (_log.shouldInfo()) {
                    _log.info("Bad handshake message #3 payload -> " + DataHelper.messageOf(ioe));
                }
                // probably payload frame/block problems
                // setDataPhase() will send termination
                if (_msg3p2FailReason < 0) {_msg3p2FailReason = NTCPConnection.REASON_FRAMING;}
            } catch (DataFormatException dfe) {
                if (_log.shouldInfo()) {
                    _log.info("Bad handshake message #3 payload -> " + DataHelper.messageOf(dfe));
                }
                // gotRI() names its own reason for every validation failure, so an
                // unset reason here means the router info itself did not parse.
                // Only a signature failure in that parse says anything about the
                // peer; a format error is a fork's serializer or a truncated
                // block, and blocking the address for that shuts out an honest
                // router that changes its mind about the format next time.
                if (_msg3p2FailReason < 0)
                    _msg3p2FailReason = msg3PayloadFailReason(dfe.getMessage());
                if (_msg3p2FailReason == NTCPConnection.REASON_SIGFAIL) {
                    // Buggy/forked and very persistent i2pd
                    // So next time we will not accept the con from this IP, rather than doing the whole handshake
                    byte[] ip = _con.getRemoteIP();
                    if (ip != null) {_context.blocklist().add(ip);}
                    _context.statManager().addRateData("ntcp.invalidInboundSignature", 1);
                }
            } catch (I2NPMessageException ime) {
                // shouldn't happen, no I2NP msgs in msg3p2
                if (_log.shouldInfo()) {
                    _log.info("Bad handshake message #3 payload -> " + DataHelper.messageOf(ime));
                }
                // setDataPhase() will send termination
                if (_msg3p2FailReason < 0) {_msg3p2FailReason = 0;}
            } finally {
                // Keep _payloadTmp for reuse - it will be released in releaseBufs()
            }

            // pass buffer for processing of "extra" data
            setDataPhase(src);
        }
    // setDataPhase() hands any bytes left in the buffer to the connection as the
    // first data frames, which is the normal case for an inbound session, so
    // nothing here reports leftover data as a handshake error.
    }

    /**
     * <p>Why a message #3 payload failed when nothing in the router info
     * validation code named a reason — that is, the router info itself did not
     * parse.
     *
     * <p>A bad signature and a bad format both arrive as the same checked
     * exception out of {@link RouterInfo#readBytes}, and the old code called
     * every one of them a signature failure and blocklisted the sender's
     * address. A fork that serialises the router info's peer list differently,
     * or a block truncated by a MTU, is not a router forging its identity, and
     * the blocklist outlives the connection.
     *
     * @param dfeMessage the parse failure's message, possibly null
     * @return {@link NTCPConnection#REASON_SIGFAIL} for a router info that did
     *         not verify its own signature, {@link NTCPConnection#REASON_FRAMING}
     *         for anything else the parse rejected
     * @since 0.9.72+
     */
    static int msg3PayloadFailReason(String dfeMessage) {
        return RouterInfo.BAD_SIGNATURE_MESSAGE.equals(dfeMessage) ?
               NTCPConnection.REASON_SIGFAIL : NTCPConnection.REASON_FRAMING;
    }

    /**
     * <p>The condition that stopped the inbound verification, in the words the
     * message #3 payload line reports it with.
     *
     * <p>{@link #verifyInbound(Hash)} records a reason byte, and the line used to
     * print the method's name instead - {@code NTCP2 verifyInbound() fail} says
     * which statement ran, not what was wrong with the peer. The two conditions
     * that byte can name are both things a reader can act on, so they go on the
     * arrow; the byte itself stays internal, it is never sent on the wire and
     * nothing greps for it.
     *
     * @param reason the byte recorded by {@link #verifyInbound(Hash)}, negative
     *               when nothing was recorded
     * @return the condition in words, never null
     * @since 0.9.72+
     */
    static String verifyFailWords(int reason) {
        switch (reason) {
            case NTCPConnection.REASON_BANNED:
                return "Peer already banlisted";
            case NTCPConnection.REASON_SKEW:
                return "Clock skew too large";
            default:
                return "Peer verification failed";
        }
    }

    /**
     * <p>Message 2 of the NTCP 2 handshake, built and queued for sending to Alice.
     * <p>Message 2 contains:
     * <ul>
     * <li>Bob's Noise public key (Y), 32 bytes</li>
     * <li>Options: padding length (2 bytes), timestamp (4 bytes)</li>
     * <li>Padding (variable length, scaled to the peer's message 1 padding:
     * 0-222 bytes, or up to the version's limit once the peer used long
     * padding)</li>
     * <li>AES-CBC MAC (16 bytes)</li>
     * </ul>
     * <p>The IV for CBC encryption must be in _prevEncrypted (extracted from
     * the last 16 bytes of Alice's X in message 1).
     * <p>After sending, transitions to IB_NTCP2_SENT_Y and waits for message 3.
     *
     * @since 0.9.36
     */
    private synchronized void prepareOutbound2() {
        // create msg 2 payload
        // i2pd's Bob scales its padding to Alice's: long padding only if her
        // message 1 came in longer than the 287-byte short handshake
        // (ProcessSessionRequestMessage sets m_IsLongPadding). Doing the same
        // puts our reply in the same size class as i2pd's Bob.
        int padlen2 = _context.random().nextInt(msg2PaddingMax(_version, _padlen1));
        int len = msg2Size(_version) + padlen2;
        byte[] tmp = new byte[len];
        // write options directly to tmp with offset so it doesn't get clobbered
        int off = len - (OPTIONS2_SIZE + MAC_SIZE + padlen2);
        DataHelper.toLong(tmp, off + 2, 2, padlen2);
        long now = (_context.clock().now() + 500) / 1000;
        DataHelper.toLong(tmp, off + 8, 4, now);
        try {
            // encrypt in-place
            _handshakeState.writeMessage(tmp, 0, tmp, off, OPTIONS2_SIZE);
        } catch (GeneralSecurityException | RuntimeException e) {
            // buffer length error, or a state error out of the noise library
            if (_log.shouldWarn())
                _log.warn("[NTCP] Bad outbound handshake message #2 -> The handshake state rejected it"
                          + "\n* Error: " + DataHelper.messageOf(e));
            fail("Bad handshake message #2 out", e);
            return;
        }
        if (_log.shouldDebug()) {
            _log.debug("After handshake message #2: " + _handshakeState.toString());
        }
        Hash h = _context.routerHash();
        SessionKey bobHash = new SessionKey(h.getData());
        _context.aes().encrypt(tmp, 0, tmp, 0, bobHash, _prevEncrypted, KEY_SIZE);
        if (padlen2 > 0) {
            _context.random().nextBytes(tmp, len - padlen2, padlen2);
            _handshakeState.mixHash(tmp, len - padlen2, padlen2);
            if (_log.shouldDebug()) {
                _log.debug("After mixhash padding (" + padlen2 + " bytes) -> Handshake message #2: " + _handshakeState.toString());
            }
        }

        changeState(State.IB_NTCP2_SENT_Y);
        _con.wantsWrite(tmp); // Send it all at once
    }

    /**
     * <p>Performs key derivation for the NTCP 2 data phase and transitions connection state.
     * <p>This method is called after successfully receiving and validating message 3.
     * It performs the following:
     * <ul>
     * <li>Splits the Noise handshake to derive ChaChaPoly cipher states</li>
     * <li>Generates SipHash keys for message authentication</li>
     * <li>Either finishes the connection or sends termination</li>
     * <li>Processes any "extra" data in the buffer for the data phase</li>
     * <li>Zeros out sensitive key material</li>
     * </ul>
     * <p>On success (_msg3p2FailReason &lt; 0):
     * <ul>
     * <li>Calls con.finishInboundEstablishment() with keys and states</li>
     * <li>Transitions to VERIFIED state</li>
     * </ul>
     * <p>On failure (_msg3p2FailReason &gt;= 0):
     * <ul>
     * <li>Calls con.failInboundEstablishment() with termination reason</li>
     * <li>Transitions to CORRUPT state</li>
     * </ul>
     * <p>Note: If you don't call this method, call {@link #fail(String)} directly.
     *
     * @param buf ByteBuffer possibly containing "extra" data for immediate processing
     *            in the data phase; typically present for inbound connections
     * @since 0.9.36
     */
    private synchronized void setDataPhase(ByteBuffer buf) {
        // Data phase ChaChaPoly keys
        CipherStatePair ckp = _handshakeState.split();
        CipherState rcvr = ckp.getReceiver();
        CipherState sender = ckp.getSender();

        // Data phase SipHash keys
        byte[][] sipkeys = generateSipHashKeys(_context, _handshakeState);
        byte[] sip_ab = sipkeys[0];
        byte[] sip_ba = sipkeys[1];

        if (_msg3p2FailReason >= 0) {
            String reason = parseReason(_msg3p2FailReason);
            if (_log.shouldInfo() || !reason.contains("banned")) {
                // Throttled: one failing or spoofed peer drives this into the
                // thousands per hour. No shouldWarn() guard - the suppressor has
                // to see every occurrence for its collapsed count to be right.
                // The reason is part of the key: one key for every reason hides a
                // rare one - a signature error, a clock skew - behind whichever
                // reason happened to be first in the window.
                _log.warnThrottled(handshakeFailKey(reason),
                                   handshakeFailRow(reason, toString()));
            }
            _con.failInboundEstablishment(sender, sip_ba, _msg3p2FailReason);
            changeState(State.CORRUPT);
        } else {
            if (_log.shouldDebug()) {
                _log.debug("[NTCP] Finished Establishment for " + this +
                          "\n* Generated SipHash key for A -> B: " + Base64.encode(sip_ab) +
                          "\n* Generated SipHash key for B -> A: " + Base64.encode(sip_ba));
            }
            // skew in seconds
            _con.finishInboundEstablishment(sender, rcvr, sip_ba, sip_ab, _peerSkew, _hisPadding);
            changeState(State.VERIFIED);
            if (buf.hasRemaining()) {
                // process "extra" data
                // This is very likely for inbound, as data should come right after message 3
                if (_log.shouldInfo()) {
                    _log.info("[NTCP] Extra data (" + buf.remaining() + " bytes) on " + this);
                }
                 _con.recvEncryptedI2NP(buf);
            }
        }
        // zero out everything
        releaseBufs(true);
        _handshakeState.destroy();
        Arrays.fill(sip_ab, (byte) 0);
        Arrays.fill(sip_ba, (byte) 0);
    }

    /**
     * <p>Validates Alice's RouterInfo and extracts the static key for comparison.
     * <p>This is a PayloadCallback method invoked during message 3 processing.
     * <p>Validations performed:
     * <ul>
     * <li>Ensures RouterInfo contains an NTCP2-capable address</li>
     * <li>Extracts and validates the "s" (static key) option</li>
     * <li>Compares static key against the Noise handshake public key</li>
     * <li>Verifies the peer's identity via verifyInbound()</li>
     * <li>Checks IP address consistency (RI-published vs. actual connection)</li>
     * <li>Validates router version, capabilities, and network ID</li>
     * <li>Stores RouterInfo in the network database</li>
     * </ul>
     * <p>Side effects:
     * <ul>
     * <li>Sets _msg3p2FailReason on validation failure</li>
     * <li>May banlist the peer hash and/or blocklist the IP</li>
     * <li>Stores RouterInfo in netdb</li>
     * <li>Sets _aliceIdent and calls con.setRemotePeer()</li>
     * </ul>
     *
     * @param ri Alice's RouterInfo from message 3
     * @param isHandshake always true; indicates this is during handshake processing
     * @param flood true if the RouterInfo should be flooded to the network
     * @throws DataFormatException if validation fails (bad sig, no static key,
     *                             key mismatch, IP mismatch, banned, etc.)
     * @since 0.9.36
     */
    @Override
    public void gotRI(RouterInfo ri, boolean isHandshake, boolean flood) throws DataFormatException {
        // Validate Alice static key
        // find address with matching version
        List<RouterAddress> addrs = ri.getTargetAddresses(NTCPTransport.STYLE, NTCPTransport.STYLE2);
        if (addrs.isEmpty()) {
            _msg3p2FailReason = NTCPConnection.REASON_S_MISMATCH;
            throw new DataFormatException("No NTCP address in RouterInfo: " + ri);
        }
        String s = null;
        String mismatchMessage = null;
        byte[] realIP = _con.getRemoteIP();
        for (RouterAddress addr : addrs) {
            String v = addr.getOption("v");
            if (v == null ||
                (!v.equals(NTCPTransport.NTCP2_VERSION) && !v.startsWith(NTCPTransport.NTCP2_VERSION_ALT))) {
                 continue;
            }
            if (s == null) {s = addr.getOption("s");}
            if (realIP != null) {
                byte[] infoIP = addr.getIP();
                if (infoIP != null && infoIP.length == realIP.length) {
                    if (infoIP.length == 16) {
                        if (((infoIP[0]) & 0xfe) == 0x02) {continue;} // ygg
                        if (DataHelper.eqCT(realIP, 0, infoIP, 0, 8)) {continue;}
                    } else if (DataHelper.eqCT(realIP, 0, infoIP, 0, realIP.length)) {continue;}
                    // We will ban and throw below after checking s
                    mismatchMessage = "IP address mismatch -> Actual IP: ".concat(Addresses.toString(realIP)).concat(" * RouterInfo publishes: ");
                }
            }
        }
        if (s == null) {
            _msg3p2FailReason = NTCPConnection.REASON_S_MISMATCH;
            throw new DataFormatException("No s in RouterInfo: " + ri);
        }
        byte[] sb = Base64.decode(s);
        if (sb == null || sb.length != KEY_SIZE) {
            _msg3p2FailReason = NTCPConnection.REASON_S_MISMATCH;
            throw new DataFormatException("BAD s in RouterInfo: " + ri);
        }
        byte[] nb = new byte[32];
        synchronized(this) {
            _handshakeState.getRemotePublicKey().getPublicKey(nb, 0); // Compare to the _handshakeState
        }
        if (!DataHelper.eqCT(sb, 0, nb, 0, KEY_SIZE)) {
            _msg3p2FailReason = NTCPConnection.REASON_S_MISMATCH;
            throw new DataFormatException("s mismatch in RouterInfo: " + ri);
        }
        _aliceIdent = ri.getIdentity();
        Hash h = _aliceIdent.calculateHash();
        // this sets the reason
        boolean ok = verifyInbound(h);
        if (!ok) {throw new DataFormatException(verifyFailWords(_msg3p2FailReason));}

        boolean isBanned = _context.banlist().isBanlisted(h) ||
                           _context.banlist().isBanlistedHostile(h) ||
                           _context.banlist().isBanlistedForever(h);

        // s is verified, we may now ban the hash
        if (mismatchMessage != null) {
            byte[] ip = _con.getRemoteIP();
            int port = _con.getRemotePort();
            String ipPort = ip != null ? TransportImpl.formatIPPort(ip, port) : "UNKNOWN";
            _banLogger.logBan(h, ipPort, "Invalid NTCP address", ADDR_BAN_DURATION, ri);
            _context.banlist().banlistRouter(h, "Invalid NTCP address",
                                             null, null, _context.clock().now() + ADDR_BAN_DURATION);
            _context.commSystem().forceDisconnect(h, "Invalid NTCP address");
            if (_log.shouldWarn() && !isBanned) {
                // One row per minute, not per newly banned peer: 300 of these in a
                // 3h19m window on a live router, and every banned peer is already in
                // the ban log file with its hash, IP:port and the term.
                _log.warnThrottled("ntcp-addr-ban", addrBanRow(h.toShortBase64()));
            }
            _msg3p2FailReason = NTCPConnection.REASON_BANNED;
            throw new DataFormatException(mismatchMessage + ri);
        }

        String cap = ri.getCapabilities();
        String bw = ri.getBandwidthTier();
        String ipPort = TransportImpl.getRouterIPPort(ri);
        boolean reachable = cap != null && cap.indexOf(Router.CAPABILITY_REACHABLE) >= 0;
        boolean unreachable = cap != null && cap.indexOf(Router.CAPABILITY_UNREACHABLE) >= 0;
        boolean isSlow = (cap != null && !cap.isEmpty()) && bw.equals("K") ||
                          bw.equals("L") || bw.equals("M") || bw.equals("N");
        String version = ri.getVersion();
        boolean isOld = VersionComparator.comp(version, "0.9.67") < 0;
        boolean isInvalidVersion = Banlist.isInvalidVersion(version);
        long now = _context.clock().now();
        String reason = "";

        if (isInvalidVersion) {
            String flag;
            if (unreachable) {
                flag = "U";
            } else if (reachable) {
                flag = "R";
            } else {
                flag = "";
            }
            reason = "Invalid Router version (" + version + " / " + bw +
                      flag + ")";
            // A version no release ever reached means the RouterInfo was built
            // by hand, so it is rejected either way; whether the identity is
            // also banlisted is the operator's call - see the version toggle
            // on /configban.
            boolean ban = _context.banlist().isInvalidVersionBanEnabled();
            if (ban) {
                _banLogger.logBan(h, ipPort, reason, 24*60*60*1000L, ri);
                _context.banlist().banlistRouter(h, reason, null, null, now + 24*60*60*1000L);
            }
            _msg3p2FailReason = NTCPConnection.REASON_BANNED;
            if (ban && _log.shouldWarn() && !isBanned) {
                _log.warn("[NTCP] Banning for 24h and disconnecting from Router [" + h.toShortBase64() + "]" +
                          " -> Invalid version " + version + " / " + bw + (unreachable ? "U" : ""));
            } else if (!ban && _log.shouldInfo()) {
                _log.info("[NTCP] Disconnecting from Router [" + h.toShortBase64() + "]" +
                          " -> Invalid version " + version + " / " + bw + (unreachable ? "U" : ""));
            }
            _context.commSystem().forceDisconnect(h, "Invalid version (" + version + ")");
            throw new DataFormatException("Invalid Router version " + version + ": " + h);
        }

        if (!reachable && isSlow && isOld) {
            reason = "Old and slow (" + version + " / " + bw + "U)";
            _banLogger.logBan(h, ipPort, reason, 60*60*1000L, ri);
            _context.banlist().banlistRouter(h, reason, null, null, now + 60*60*1000L);
            _msg3p2FailReason = NTCPConnection.REASON_BANNED;
            if (_log.shouldInfo() && !isBanned)
                _log.info("[NTCP] Banning for 1h and disconnecting from Router [" + h.toShortBase64() + "]" +
                          " -> " + version + " / " + bw + (unreachable ? "U" : ""));
            _context.commSystem().forceDisconnect(h, "Old and slow (" + version + ")");
            throw new DataFormatException("Old and slow: " + h);
        }

        if (Banlist.publishesContradictoryCaps(cap)) {
            reason = "Invalid published capabilities (RU)";
            // R and U are mutually exclusive, so the RouterInfo is self-
            // contradictory and is rejected either way; banning the identity
            // is the operator's call - see the reachability toggle on
            // /configban.
            boolean ban = _context.banlist().isRUCapsBanEnabled();
            if (ban) {
                _banLogger.logBan(h, ipPort, reason, 24*60*60*1000L, ri);
                _context.banlist().banlistRouter(h, reason, null, null, now + 24*60*60*1000L);
            }
            _msg3p2FailReason = NTCPConnection.REASON_BANNED;
            if (ban && _log.shouldWarn() && !isBanned) {
                _log.warn("[NTCP] Banning for 24h and disconnecting from Router [" + h.toShortBase64() + "]" +
                          " -> Publishing both R and U caps");
            } else if (!ban && _log.shouldInfo()) {
                _log.info("[NTCP] Disconnecting from Router [" + h.toShortBase64() + "]" +
                          " -> Publishing both R and U caps");
            }
            _context.commSystem().forceDisconnect(h, "Invalid published capabilities (RU)");
            throw new DataFormatException("Invalid caps (RU): " + h);
        }

        try {
            RouterInfo old = _context.netDb().store(h, ri);
            if (flood && !ri.equals(old)) {
                FloodfillNetworkDatabaseFacade fndf = (FloodfillNetworkDatabaseFacade) _context.netDb();
                if (fndf.floodConditional(ri)) {
                    if (_log.shouldDebug()) {
                        _log.debug("Flooded RouterInfo [" + h.toShortBase64() + "]");
                    }
                } else {
                    if (_log.shouldInfo()) {
                        _log.info("Flood request declined for RouterInfo [" + h.toShortBase64() + "]");
                    }
                }
            }
        } catch (IllegalArgumentException iae) {
            ok = verifyInboundNetworkID(ri);
            if (!ok) {throw new DataFormatException("NTCP2 network ID mismatch");}
            // keep only the cause, the log line below names the router already
            reason = storeFailCause(iae);
            if (_log.shouldInfo()) {
                _log.info("[NTCP] RouterInfo store failed for [" + h.toShortBase64() + "]: " + reason);
            }
            if (_msg3p2FailReason <= 0) {_msg3p2FailReason = NTCPConnection.REASON_MSG3;}
            throw new DataFormatException("RouterInfo rejected: " + reason, iae);
        }
        _con.setRemotePeer(_aliceIdent);
    }

    /** <p>How long an identity whose router info does not describe its address bans. */
    private static final long ADDR_BAN_DURATION = 4 * 60 * 60 * 1000L;

    /**
     * <p>The row for an identity banned over an address its router info does not describe.
     * <p>The term used to be a literal - {@code "Banning for 4h"} beside a ban written with
     * {@code 4*60*60*1000L} two statements earlier - so retuning the term left the log
     * claiming a duration the ban list had never granted. It comes from the value the ban is
     * written with now, and {@link DataHelper#formatDuration} picks the unit.
     *
     * @param shortHash the peer's 6-character base64 hash, as the row names it
     * @return the row, one line, never null
     * @since 0.9.72+
     */
    static String addrBanRow(String shortHash) {
        return "[NTCP] Banning for " + DataHelper.formatDuration(ADDR_BAN_DURATION) +
               " and disconnecting from Router [" + shortHash + "] -> Invalid address";
    }

    /**
     * <p>Receives and validates Alice's option preferences from message 3.
     * <p>Parses the options byte array into an NTCP2Options object containing
     * negotiated parameters like congestion control and flags.
     *
     * @param options the options byte array from Alice
     * @param isHandshake always true; indicates this is during handshake processing
     * @since 0.9.36
     */
    @Override
    public synchronized void gotOptions(byte[] options, boolean isHandshake) {
        NTCP2Options hisPadding = NTCP2Options.fromByteArray(options);
        if (hisPadding == null) {
            if (_log.shouldWarn()) {
                _log.warn("[NTCP] Received options length " + options.length + " on: " + this);
            }
            return;
        }
        _hisPadding = hisPadding;
    }

    /**
     * <p>Receives padding information from message 3.
     * <p>NTCP 2 padding is handled differently - the actual padding data is
     * not separately tracked in this implementation.
     *
     * @param paddingLength the length of padding in the frame
     * @param frameLength the total length of the frame including padding
     * @since 0.9.36
     */
    @Override
    public void gotPadding(int paddingLength, int frameLength) {
        // Illegal during handshake - no-op
    }

    /**
     * <p>Illegal during handshake - termination is only valid after connection is established.
     * Stub implementations are required by the PayloadCallback interface, and these
     * payload types will never be received.
     *
     * @param reason the termination reason code
     * @param lastReceived the number of bytes received when termination occurred
     * @since 0.9.36
     */
    @Override
    public void gotTermination(int reason, long lastReceived) {
        // Illegal during handshake - no-op
    }
    /**
     * <p>Illegal during handshake - unknown payload types should not appear.
     *
     * @param type the unknown payload type
     * @param len the payload length
     * @since 0.9.36
     */
    public void gotUnknown(int type, int len) {
        // Illegal during handshake - no-op
    }
    /**
     * <p>Illegal during handshake - date/time is only in the options, not a separate payload.
     *
     * @param time ignored, since the payload is never parsed during the handshake
     * @since 0.9.36
     */
    public void gotDateTime(long time) {
        // Illegal during handshake - no-op
    }
    /**
     * <p>Illegal during handshake - I2NP messages are only in the data phase.
     *
     * @param msg the I2NP message
     * @since 0.9.36
     */
    public void gotI2NP(I2NPMessage msg) {
        // Illegal during handshake - no-op
    }

    /**
     * <p>Handles handshake failure by transitioning to CORRUPT state and cleaning up.
     * <p>Overrides the base implementation to additionally destroy the Noise
     * handshake state for security.
     *
     * @param reason the failure reason string
     * @param e the exception that caused the failure, or null
     * @param bySkew true if failure was due to clock skew (suppresses stat collection)
     * @since 0.9.16
     */
    @Override
    protected synchronized void fail(String reason, Exception e, boolean bySkew) {
        super.fail(reason, e, bySkew);
        if (_handshakeState != null) {
            if (_log.shouldDebug()) {
                _log.debug("[NTCP] State at handshake failure: " + _handshakeState);
            }
            _handshakeState.destroy();
        }
    }

    /**
     * <p>Releases buffers and resources held by this state machine.
     * <p>Must be called exactly once when the handshake completes (success or failure).
     * Caller must hold synchronization.
     * <p>Actions:
     * <ul>
     * <li>Zeros out _X buffer for security</li>
     * <li>Releases _X and _msg3tmp buffers back to caches</li>
     * </ul>
     *
     * @param isVerified true if handshake succeeded; false if it failed
     * @since 0.9.16
     */
    @Override
    protected void releaseBufs(boolean isVerified) {
        if (_released) {return;}
        _released = true;
        super.releaseBufs(isVerified);
        Arrays.fill(_X, (byte) 0);
        SimpleByteCache.release(_X);
        if (_msg3tmp != null) {
            _dataReadBufs.release(_msg3tmp, false);
            _msg3tmp = null;
        }
        if (_payloadTmp != null) {
            _dataReadBufs.release(_payloadTmp, false);
            _payloadTmp = null;
        }
    }

    /**
     * <p>The row for a first handshake message that arrived in pieces.
     * <p>TCP hands over a handshake in whatever segments it has, so a read shorter than
     * the message is the normal path and not a failure: the bytes are buffered and the
     * decode runs when the rest arrives. The row used to be a warning reading
     * {@code Insufficient data for handshake -> Received 1 bytes, need 64 * Inbound: ...}
     * - a failure's words for a routine read, two counts joined by a comma instead of
     * labelled, "1 bytes" for a single byte, and 145 characters on one line.
     *
     * @param received bytes of message 1 held so far, in bytes
     * @param needed the size message 1 has to reach, in bytes
     * @param peer this state as it renders itself - direction, address and the
     *             handshake stage reached
     * @return the row on two lines, never null
     * @since 0.9.72+
     */
    static String partialMsg1Row(int received, int needed, String peer) {
        return "[NTCP] First handshake message incomplete -> Buffering it" +
               " * Received: " + received + (received == 1 ? " byte" : " bytes") +
               " * Needed: " + needed + " bytes\n* " + peer;
    }

    /**
     * <p>The row for an inbound NTCP2 message 1 that failed its own AEAD check.
     * <p>The stage is named in words, not as a message number: both rows used to read
     * "Bad handshake #1", and "#1" is the specification's numbering, which a reader with
     * no spec open cannot resolve. The peer and the byte counts go on house segments
     * beside the outcome - the fail-now row spent its second line on "All bytes received
     * but the handshake failed", a sentence that restated the subject and named no value,
     * and the delayed row joined the address and its clause with a comma. 27 of the two
     * rows landed in a 21-minute window on a live router.
     * <p>The two outcomes share the subject because they are the same event read two ways:
     * the check failed, and what happens next depends only on whether enough bytes are in
     * hand to decide it.
     *
     * @param outcome what the failure is taken for, in words, after the arrow
     * @param peer the remote address, as {@link #remoteIPString()} renders it
     * @param received bytes of message 1 in hand, in bytes
     * @param needed bytes still wanted before the failure can be decided, 0 when the
     *               bytes in hand are already enough to fail now
     * @return the row on two lines - the finding, then the peer and the counts
     * @since 0.9.72+
     */
    static String msg1FailRow(String outcome, String peer, int received, int needed) {
        return "[NTCP] First handshake message failed its check -> " + outcome +
               "\n* Peer: " + peer + " * Received: " + received + " bytes" +
               (needed > 0 ? " * Still needed: " + needed + " bytes" : "");
    }

    /**
     * <p>The same failure at debug, where the bytes themselves are the point: the first
     * eight of the initiator's X, so two rows from one address can be seen to be the
     * same probe, and how far the read is from being decidable.
     *
     * @param xHead the first eight bytes of X, Base 64 encoded
     * @param received bytes of message 1 in hand, in bytes
     * @param needed bytes still wanted before the failure can be decided, in bytes
     * @return the row on two lines - the finding, then the three values
     * @since 0.9.72+
     */
    static String msg1ProbeRow(String xHead, int received, int needed) {
        return "[NTCP] First handshake message failed its check -> Waiting for more bytes" +
               "\n* X: " + xHead + " * Received: " + received + " bytes" +
               " * Still needed: " + needed + " bytes";
    }

    /**
     * <p>The failure reason for a handshake that message 1 could not complete, as it is
     * carried by {@link #getFailReason()} and the row {@code fail()} writes.
     * <p>It used to read "Bad handshake message #1: X = ... remaining = N" - a message
     * number no reader can resolve, and two {@code key=value} pairs where the house form
     * is a labelled segment. The reason goes into a row after that row's own arrow, so
     * its segments have to be the same shape as the row's.
     *
     * @param xHead the first bytes of X, Base 64 encoded, as far as the row prints them
     * @param remaining bytes still in the buffer when the check failed, in bytes
     * @return the reason and its two values, never null
     * @since 0.9.72+
     */
    static String msg1FailReason(String xHead, int remaining) {
        return "First handshake message failed its check * X: " + xHead +
               " * Remaining: " + remaining + " bytes";
    }

    /**
     * <p>The row for an inbound handshake refused while its third message was read.
     * <p>The row used to read {@code Handshake failure -> Handshake confirmation
     * failed}: both halves of the arrow said the same thing, because the reason string
     * already names the handshake stage. What the reader needs on the left is what the
     * router did with the peer, and the reason belongs after the arrow, where it is the
     * cause and not a restatement of the subject.
     * <p>The peer goes on its own line. An address is one indivisible value, and with a
     * v6 address and a peer hash the head and the peer together run past the house
     * limit for an emitted line.
     *
     * @param reason the failure in words, from {@link #parseReason(int)}
     * @param peer this state as it renders itself - direction, address, peer hash and
     *             the handshake stage reached
     * @return the row on two lines, never null
     * @since 0.9.72+
     */
    static String handshakeFailRow(String reason, String peer) {
        return "[NTCP] Rejecting an inbound connection -> " + reason +
               "\n* " + peer;
    }

    /**
     * <p>The suppression key for that row: one per reason, not one for the whole
     * family.
     * <p>A single key collapses every reason into one row, and the row printed is the
     * first one seen in the window - so a signature error or an excessive clock skew is
     * hidden behind whichever reason happened to arrive first, and the collapsed count
     * claims they were the same finding. Two reasons are two findings about two
     * different parts of the handshake.
     *
     * @param reason the failure in words, from {@link #parseReason(int)}
     * @return the key to hand to the {@code *Throttled} log methods, never null
     * @since 0.9.72+
     */
    static String handshakeFailKey(String reason) {
        return "ntcp2-handshake-fail-" + reason;
    }

    /**
     * <p>The skew as a labelled segment, in the direction the peer's clock sits from
     * ours.
     * <p>The direction is part of the finding, not decoration: a peer four minutes behind
     * has a drifted clock, one four minutes ahead is set wrong or is replaying an old
     * handshake, and the two numbers were identical in the row. The value goes through
     * {@link DataHelper#formatDuration} because a raw millisecond count is not a duration -
     * 58 of these rows on a live router in 9h52m read {@code (277000ms)}, which the reader
     * has to divide by a thousand before they know whether the peer is minutes or hours
     * out.
     *
     * @param skewMs how far the peer's clock sits from ours, in ms, never negative
     * @param peerBehind true when the peer's clock is behind ours
     * @return the {@code Skew: 4m behind} segment, never null
     * @since 0.9.72+
     */
    static String skewWords(long skewMs, boolean peerBehind) {
        return "Skew: " + DataHelper.formatDuration(skewMs) +
               (peerBehind ? " behind" : " ahead");
    }

    /**
     * <p>The row for a handshake timestamp this router cannot accept.
     * <p>The old row named nothing it could act on: {@code [NTCP] Excessive clock skew
     * (277000ms) on Inbound: 87.240.240.102:8907 (first message received)} - no arrow to
     * say what the router did about the skew, the size as a raw millisecond count, and the
     * peer reached through the establish state's own {@code toString()} rather than by a
     * label. The outcome differs between the two places a skew is caught - a skew seen in
     * message 1 is answered anyway, so the peer learns our time, while a skew still
     * standing at message 3 bans the peer - so the caller names it.
     *
     * @param outcome what the router does about the skew, capitalized, after the arrow
     * @param skewMs how far the peer's clock sits from ours, in ms, never negative
     * @param peerBehind true when the peer's clock is behind ours
     * @param peerSegs the peer, each segment already in its house form - a truncated hash
     *                 in brackets, or the connection's direction and address
     * @return the row, its segments packed onto as few lines as the column allows
     * @since 0.9.72+
     */
    static String skewRow(String outcome, long skewMs, boolean peerBehind,
                          String... peerSegs) {
        String[] segs = new String[peerSegs.length + 1];
        segs[0] = skewWords(skewMs, peerBehind);
        System.arraycopy(peerSegs, 0, segs, 1, peerSegs.length);
        return Log.packRow("[NTCP] Inbound handshake clock skew too large -> " + outcome,
                           segs);
    }

    /**
     * <p>Converts a termination reason code to a human-readable string.
     * <p>Reason codes are defined in {@link NTCPConnection} and used in termination
     * messages to indicate why a connection failed.
     *
     * @param reasonCode the numeric reason code from NTCPConnection
     * @return a descriptive string for the reason code
     */
    public static String parseReason(int reasonCode) {
        switch (reasonCode) {
            case 0: return "Unspecified";
            case 1: return "Termination";
            case 2: return "Timeout";
            case 3: return "Shutdown";
            case 4: return "AEAD error";
            case 5: return "Options error";
            case 6: return "Signature type error";
            case 7: return "Excessive clock skew";
            case 8: return "Padding error";
            case 9: return "Framing error";
            case 10: return "Payload error";
            case 11: return "Handshake request failed";
            case 12: return "Handshake response failed";
            case 13: return "Handshake confirmation failed";
            case 14: return "Frame timeout";
            case 15: return "Signature error";
            case 16: return "Session keys do not match";
            case 17: return "Router is banned";
            case 18: return "Token error";
            case 19: return "Peer at its connection limit";
            case 20: return "Incompatible version";
            case 21: return "Wrong network ID";
            case 22: return "Connection replaced";
            default: return "Unknown error";
        }
    }

}

package net.i2p.router.transport.udp;

import net.i2p.I2PAppContext;
import net.i2p.crypto.EncType;
import net.i2p.crypto.HKDF;
import net.i2p.crypto.SigType;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.Signature;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.util.Log;
import java.util.Arrays;

/**
 * <p>SSU2 Utils and constants.
 *
 * @since 0.9.54
 */
final class SSU2Util {
    /**
     * <p>SSU2 protocol version number.
     */
    public static final int PROTOCOL_VERSION = 2;

    /**
     * <p>The oldest SSU2 version accepted when establishing.
     * Reject earlier versions as unsupported.
     *
     * @since 0.9.71
     */
    public static final int MIN_SUPPORTED_VERSION = 2;

    /**
     * <p>The newest SSU2 version accepted when establishing.
     *
     * @since 0.9.71
     */
    public static final int MAX_SUPPORTED_VERSION = 4;

    /**
     * <p>True if the given version is accepted when establishing.
     * The only supported versions are in {@link #MIN_SUPPORTED_VERSION}
     * to {@link #MAX_SUPPORTED_VERSION} inclusive.
     *
     * @param version the peer's SSU2 version
     * @return true if the version is supported
     * @since 0.9.71
     */
    public static boolean isSupportedVersion(int version) {
        return version >= MIN_SUPPORTED_VERSION && version <= MAX_SUPPORTED_VERSION;
    }

    /** <p>32 bytes, X25519 public key length. */
    public static final int KEY_LEN = EncType.ECIES_X25519.getPubkeyLen();
    /** <p>16 bytes, MAC tag length. */
    public static final int MAC_LEN = 16;
    /** <p>12 bytes, ChaCha20 nonce length. */
    public static final int CHACHA_IV_LEN = 12;
    /** <p>32 bytes, introductory key length. */
    public static final int INTRO_KEY_LEN = 32;
    /** <p>16 bytes, short (data) header size. */
    public static final int SHORT_HEADER_SIZE = 16;
    /** <p>32 bytes, long (handshake) header size. */
    public static final int LONG_HEADER_SIZE = 32;
    /** <p>64 bytes, combined long header and key. */
    public static final int SESSION_HEADER_SIZE = LONG_HEADER_SIZE + KEY_LEN;

    /**
     * <p>Bytes the Noise F token adds to the session request (message 1) for the
     * post-quantum versions: the ML-KEM encapsulation key plus its MAC. Zero
     * for version 2, which has no PQ frame. Noise writes this frame between
     * the ephemeral key and the encrypted payload, so the payload staging
     * offset, the packet length, and the padding budget all have to account
     * for it. An unsupported version is an error rather than a zero-length
     * frame, which would silently omit the frame and fail the tag check.
     *
     * @param version the negotiated SSU2 version
     * @return the PQ frame length in bytes, 0 for version 2
     * @throws IllegalArgumentException if the version is not 2, 3 or 4
     */
    static int pqRequestExtra(int version) {
        switch (version) {
            case 2:
                return 0;
            case 3:
                return MAC_LEN + EncType.MLKEM512_X25519_INT.getPubkeyLen();
            case 4:
                return MAC_LEN + EncType.MLKEM768_X25519_INT.getPubkeyLen();
            default:
                throw new IllegalArgumentException("Bad version " + version);
        }
    }

    /**
     * <p>Bytes the Noise F token adds to the session created (message 2) for the
     * post-quantum versions: the ML-KEM ciphertext plus its MAC. Zero for
     * version 2, which has no PQ frame. Same position rules as
     * {@link #pqRequestExtra(int)}, but the ciphertext is smaller than the
     * encapsulation key for MLKEM-768, which is why a session created fits a
     * smaller MTU than a session request.
     *
     * @param version the negotiated SSU2 version
     * @return the PQ frame length in bytes, 0 for version 2
     * @throws IllegalArgumentException if the version is not 2, 3 or 4
     */
    static int pqCreatedExtra(int version) {
        switch (version) {
            case 2:
                return 0;
            case 3:
                return MAC_LEN + EncType.MLKEM512_X25519_CT.getPubkeyLen();
            case 4:
                return MAC_LEN + EncType.MLKEM768_X25519_CT.getPubkeyLen();
            default:
                throw new IllegalArgumentException("Bad version " + version);
        }
    }

    /** <p>Offset of destination connection ID in header. */
    public static final int DEST_CONN_ID_OFFSET = 0;
    /** <p>Offset of packet number in header. */
    public static final int PKT_NUM_OFFSET = 8;
    /** <p>Length of packet number field in bytes. */
    public static final int PKT_NUM_LEN = 4;
    /** <p>Offset of message type in header. */
    public static final int TYPE_OFFSET = 12;
    /** <p>Offset of protocol version in header. */
    public static final int VERSION_OFFSET = 13;
    /** <p>Offset of short header flags. */
    public static final int SHORT_HEADER_FLAGS_OFFSET = 13;
    /** <p>Length of short header flags in bytes. */
    public static final int SHORT_HEADER_FLAGS_LEN = 3;
    /** <p>Offset of network ID in header. */
    public static final int NETID_OFFSET = 14;
    /** <p>Offset of long header flags. */
    public static final int LONG_HEADER_FLAGS_OFFSET = 15;
    /** <p>Offset of source connection ID in long header. */
    public static final int SRC_CONN_ID_OFFSET = 16;
    /** <p>Offset of token in long header. */
    public static final int TOKEN_OFFSET = 24;

    /** <p>Length of header protection sample in bytes. */
    public static final int HEADER_PROT_SAMPLE_LEN = 12;
    /** <p>Total header protection sample length for both samples. */
    public static final int TOTAL_PROT_SAMPLE_LEN = 2 * HEADER_PROT_SAMPLE_LEN;
    /** <p>Offset of first header protection sample. */
    public static final int HEADER_PROT_SAMPLE_1_OFFSET = 2 * HEADER_PROT_SAMPLE_LEN;
    /** <p>Offset of second header protection sample. */
    public static final int HEADER_PROT_SAMPLE_2_OFFSET = HEADER_PROT_SAMPLE_LEN;
    /** <p>Length of header protection data in bytes. */
    public static final int HEADER_PROT_DATA_LEN = 8;
    /** <p>Offset of first header protection region (dest conn ID). */
    public static final int HEADER_PROT_1_OFFSET = DEST_CONN_ID_OFFSET;
    /** <p>Offset of second header protection region (packet number). */
    public static final int HEADER_PROT_2_OFFSET = PKT_NUM_OFFSET;

    /** <p>Maximum padding for data packets. */
    public static final int PADDING_MAX = 32;
    /** <p>Maximum padding for session request. */
    public static final int PADDING_MAX_SESSION_REQUEST = 32;
    /** <p>Maximum padding for session created. */
    public static final int PADDING_MAX_SESSION_CREATED = 64;

    /**
     * <p>Minimum short-header data message size, 40 bytes. No minimum
     * here includes the IP or UDP headers.
     */
    public static final int MIN_DATA_LEN = SHORT_HEADER_SIZE + TOTAL_PROT_SAMPLE_LEN;
    /** <p>Long message type minimum length in bytes (56). */
    public static final int MIN_LONG_DATA_LEN = LONG_HEADER_SIZE + TOTAL_PROT_SAMPLE_LEN;
    /** <p>Handshake message type minimum length in bytes (88). */
    public static final int MIN_HANDSHAKE_DATA_LEN = SESSION_HEADER_SIZE + TOTAL_PROT_SAMPLE_LEN;
    /** <p>Token request minimum length in bytes (56). */
    public static final int MIN_TOKEN_REQUEST_LEN = MIN_LONG_DATA_LEN;
    /** <p>Retry message minimum length in bytes (56). */
    public static final int MIN_RETRY_LEN = MIN_LONG_DATA_LEN;
    /** <p>Session request minimum length in bytes (88). */
    public static final int MIN_SESSION_REQUEST_LEN = MIN_HANDSHAKE_DATA_LEN;
    /** <p>Session created minimum length in bytes (88). */
    public static final int MIN_SESSION_CREATED_LEN = MIN_HANDSHAKE_DATA_LEN;

    /** <p>3 byte block header. */
    public static final int FIRST_FRAGMENT_HEADER_SIZE = SSU2Payload.BLOCK_HEADER_SIZE;

    /**
     * <p>5 for flag and msg number in followon block.
     */
    public static final int DATA_FOLLOWON_EXTRA_SIZE = 5;

    /** <p>3 byte block header + 4 byte msg ID + 1 byte fragment info = 8. */
    public static final int FOLLOWON_FRAGMENT_HEADER_SIZE = SSU2Payload.BLOCK_HEADER_SIZE + DATA_FOLLOWON_EXTRA_SIZE;

    /** <p>16 byte short header. */
    public static final int DATA_HEADER_SIZE = SHORT_HEADER_SIZE;

    /**
     * <p>The message types, 0-11, as bytes.
     * Message type flag for session request.
     */
    public static final byte SESSION_REQUEST_FLAG_BYTE = UDPPacket.PAYLOAD_TYPE_SESSION_REQUEST;
    /** <p>Message type flag for session created. */
    public static final byte SESSION_CREATED_FLAG_BYTE = UDPPacket.PAYLOAD_TYPE_SESSION_CREATED;
    /** <p>Message type flag for session confirmed. */
    public static final byte SESSION_CONFIRMED_FLAG_BYTE = UDPPacket.PAYLOAD_TYPE_SESSION_CONFIRMED;
    /** <p>Message type flag for data. */
    public static final byte DATA_FLAG_BYTE = UDPPacket.PAYLOAD_TYPE_DATA;
    /** <p>Message type flag for peer test. */
    public static final byte PEER_TEST_FLAG_BYTE = UDPPacket.PAYLOAD_TYPE_TEST;
    /** <p>Message type flag for retry. */
    public static final byte RETRY_FLAG_BYTE = 9;
    /** <p>Message type flag for token request. */
    public static final byte TOKEN_REQUEST_FLAG_BYTE = 10;
    /** <p>Message type flag for hole punch. */
    public static final byte HOLE_PUNCH_FLAG_BYTE = 11;

    /**
     * <p>The header type in words, for a log message or a report. Types 0-8 are
     * shared with the payload types named by {@link UDPPacket#payloadTypeToString},
     * 9-11 are SSU2 only.
     * <p>
     * A type read out of a trial decryption is not trustworthy - the trial
     * decrypt is not authenticated - so a caller printing an unmapped value must
     * say the value is unrecognized rather than guess at it.
     *
     * @param type the header type byte, 0 to 255
     * @return the words for the type, or null if this router does not define it
     * @since 0.9.72+
     */
    static String headerTypeToString(int type) {
        if (type >= 0 && type <= UDPPacket.MAX_PAYLOAD_TYPE) {
            return UDPPacket.payloadTypeToString(type);
        }
        switch (type) {
            case RETRY_FLAG_BYTE:         return "Retry";
            case TOKEN_REQUEST_FLAG_BYTE: return "Token Request";
            case HOLE_PUNCH_FLAG_BYTE:    return "Hole Punch";
            default:                      return null;
        }
    }

    /**
     * <p>The header type in words with the raw byte beside it for grepping, the form
     * every log record that names a header type uses: {@code Session Request
     * (2)}, or {@code Not a defined type (255)} for a value this router does not
     * define. A bare {@code Type: 2} is not a finding - only the spec says what 2
     * is, and the reader at 3am does not have the spec open.
     *
     * @param type the header type byte, 0 to 255
     * @return the words and the number, never null
     * @since 0.9.72+
     */
    static String headerTypeLabel(int type) {
        String words = headerTypeToString(type);
        return (words != null ? words : "Not a defined type") + " (" + type + ')';
    }

    /**
     * <p>An opaque 64-bit SSU2 identifier - a connection ID or a Retry token - as sixteen
     * hex digits.
     * <p>Not a quantity, so not a decimal number. These ids are random 64-bit values and a
     * Java long prints half of them negative: a live router logged {@code ConnID:
     * -7151825711813521182}, which reads as an error, is 20 characters wide, and is not the
     * value on the wire. A fixed 18-character field also keeps a header block inside the log
     * page, which a 20-character signed value does not.
     *
     * @param id the identifier, signed as it was read from the wire
     * @return {@code 0x} and the unsigned value in sixteen lower-case hex digits
     * @since 0.9.72+
     */
    static String hexId(long id) {
        String hex = Long.toHexString(id);
        return "0x" + "0000000000000000".substring(hex.length()) + hex;
    }

    /**
     * <p>The message for an identifier that does not match the one we hold, both values in
     * the hex form above and labelled so the reader can tell which side is ours.
     * <p>The old form was {@code "Connection ID mismatch -> 1: -7151825711813521182 2:
     * 5241665311957534871"} - "1" and "2" never said which value came from the packet, and
     * both were signed decimals.
     *
     * @param what the identifier in words, e.g. {@code "Connection ID"}
     * @param expected the value we hold
     * @param actual the value the packet carried
     * @return the message, on one line
     * @since 0.9.72+
     */
    static String idMismatch(String what, long expected, long actual) {
        return what + " mismatch -> Expected " + hexId(expected) + " got " + hexId(actual);
    }


    /** <p>HKDF info string for session created header key derivation. */
    public static final String INFO_CREATED =   "SessCreateHeader";
    /** <p>HKDF info string for session confirmed key derivation. */
    public static final String INFO_CONFIRMED = "SessionConfirmed";
    /** <p>HKDF info string for data packet key derivation. */
    public static final String INFO_DATA =      "HKDFSSU2DataKeys";

    /** <p>Empty byte array, used as HKDF salt. */
    public static final byte[] ZEROLEN = new byte[0];
    /** <p>All-zero key of KEY_LEN bytes. */
    public static final byte[] ZEROKEY = new byte[KEY_LEN];

    /** <p>Prologue for relay request signatures. */
    public static final byte[] RELAY_REQUEST_PROLOGUE = DataHelper.getASCII("RelayRequestData");
    /** <p>Prologue for relay response signatures. */
    public static final byte[] RELAY_RESPONSE_PROLOGUE = DataHelper.getASCII("RelayAgreementOK");
    /** <p>Prologue for peer test signatures. */
    public static final byte[] PEER_TEST_PROLOGUE = DataHelper.getASCII("PeerTestValidate");

    /** <p>Peer test accepted. */
    public static final int TEST_ACCEPT = 0;
    /** <p>Rejected by Bob: unspecified reason. */
    public static final int TEST_REJECT_BOB_UNSPEC = 1;
    /** <p>Rejected by Bob: no Charlie. */
    public static final int TEST_REJECT_BOB_NO_CHARLIE = 2;
    /** <p>Rejected by Bob: limit reached. */
    public static final int TEST_REJECT_BOB_LIMIT = 3;
    /** <p>Rejected by Bob: signature failure. */
    public static final int TEST_REJECT_BOB_SIGFAIL = 4;
    /** <p>Rejected by Bob: address mismatch. */
    public static final int TEST_REJECT_BOB_ADDRESS = 5;
    /** <p>Rejected by Charlie: unspecified reason. */
    public static final int TEST_REJECT_CHARLIE_UNSPEC = 64;
    /** <p>Rejected by Charlie: address mismatch. */
    public static final int TEST_REJECT_CHARLIE_ADDRESS = 65;
    /** <p>Rejected by Charlie: limit reached. */
    public static final int TEST_REJECT_CHARLIE_LIMIT = 66;
    /** <p>Rejected by Charlie: signature failure. */
    public static final int TEST_REJECT_CHARLIE_SIGFAIL = 67;
    /** <p>Rejected by Charlie: already connected. */
    public static final int TEST_REJECT_CHARLIE_CONNECTED = 68;
    /** <p>Rejected by Charlie: banned. */
    public static final int TEST_REJECT_CHARLIE_BANNED = 69;
    /** <p>Rejected by Charlie: unknown Alice. */
    public static final int TEST_REJECT_CHARLIE_UNKNOWN_ALICE = 70;

    /** <p>Relay accepted. */
    public static final int RELAY_ACCEPT = 0;
    /** <p>Rejected by Bob: unspecified reason. */
    public static final int RELAY_REJECT_BOB_UNSPEC = 1;
    /** <p>Rejected by Bob: Charlie is banned. */
    public static final int RELAY_REJECT_BOB_BANNED_CHARLIE = 2;
    /** <p>Rejected by Bob: limit reached. */
    public static final int RELAY_REJECT_BOB_LIMIT = 3;
    /** <p>Rejected by Bob: signature failure. */
    public static final int RELAY_REJECT_BOB_SIGFAIL = 4;
    /** <p>Rejected by Bob: no tag found. */
    public static final int RELAY_REJECT_BOB_NO_TAG = 5;
    /** <p>Rejected by Bob: unknown Alice. */
    public static final int RELAY_REJECT_BOB_UNKNOWN_ALICE = 6;
    /** <p>Rejected by Charlie: unspecified reason. */
    public static final int RELAY_REJECT_CHARLIE_UNSPEC = 64;
    /** <p>Rejected by Charlie: address mismatch. */
    public static final int RELAY_REJECT_CHARLIE_ADDRESS = 65;
    /** <p>Rejected by Charlie: limit reached. */
    public static final int RELAY_REJECT_CHARLIE_LIMIT = 66;
    /** <p>Rejected by Charlie: signature failure. */
    public static final int RELAY_REJECT_CHARLIE_SIGFAIL = 67;
    /** <p>Rejected by Charlie: already connected. */
    public static final int RELAY_REJECT_CHARLIE_CONNECTED = 68;
    /** <p>Rejected by Charlie: banned. */
    public static final int RELAY_REJECT_CHARLIE_BANNED = 69;
    /** <p>Rejected by Charlie: unknown Alice. */
    public static final int RELAY_REJECT_CHARLIE_UNKNOWN_ALICE = 70;

    /**
     * <p>The words for a peer-test response code, or null for a value this router
     * does not define.
     *
     * <p>A peer test reports why it stopped as a one-byte code, and the code is
     * meaningless without the words: {@code Status: 66} does not say that Charlie
     * had already introduced too many peers, which is the one reason an operator
     * can act on. The Bob codes (1-5) and the Charlie codes (64-70) share their
     * numbering with the relay family below but not their meanings, so the two
     * families are mapped separately.
     *
     * @param code the response code from a PeerTest message
     * @return the reason in words, or null if this code is not one we define
     * @since 0.9.72+
     */
    static String testCodeToString(int code) {
        switch (code) {
            case TEST_ACCEPT:                         return "Accepted";
            case TEST_REJECT_BOB_UNSPEC:              return "Rejected by Bob, no reason given";
            case TEST_REJECT_BOB_NO_CHARLIE:          return "Rejected by Bob, no introducer available";
            case TEST_REJECT_BOB_LIMIT:               return "Rejected by Bob, peer test limit reached";
            case TEST_REJECT_BOB_SIGFAIL:             return "Rejected by Bob, signature failed";
            case TEST_REJECT_BOB_ADDRESS:             return "Rejected by Bob, address mismatch";
            case TEST_REJECT_CHARLIE_UNSPEC:          return "Rejected by the introducer, no reason given";
            case TEST_REJECT_CHARLIE_ADDRESS:         return "Rejected by the introducer, address mismatch";
            case TEST_REJECT_CHARLIE_LIMIT:           return "Rejected by the introducer, introduction limit reached";
            case TEST_REJECT_CHARLIE_SIGFAIL:         return "Rejected by the introducer, signature failed";
            case TEST_REJECT_CHARLIE_CONNECTED:       return "Rejected by the introducer, already connected";
            case TEST_REJECT_CHARLIE_BANNED:          return "Rejected by the introducer, peer is banned";
            case TEST_REJECT_CHARLIE_UNKNOWN_ALICE:   return "Rejected by the introducer, unknown requester";
            default:                                  return null;
        }
    }

    /**
     * <p>The clock skew as a labelled segment, in the direction the peer's clock sits
     * from ours, with the size from {@link DataHelper#formatDuration}.
     * <p>The direction is part of the finding: a peer four minutes behind has a drifted
     * clock, one four minutes ahead is set wrong or is replaying an old handshake. The
     * SSU2 rows used to print the signed millisecond count in parentheses -
     * {@code Too skewed (-288027ms) in HolePunch} - so the reader divided by a thousand
     * by hand and could not tell a drifted clock from a replay without the sign.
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
     * <p>The row for an SSU2 timestamp this router cannot accept, naming which exchange
     * the timestamp came in and what the router did about it.
     * <p>The old rows - {@code [SSU] Too skewed (-288027ms) in HolePunch from <id>},
     * {@code Too skewed for relay intro from <peer>} - had no arrow, so the reader was
     * told a measurement and not the consequence; the size was a raw signed millisecond
     * count; and the peer reached through a {@code toString()} rather than by a label.
     *
     * @param what which exchange carried the timestamp, e.g. {@code Hole punch}
     * @param outcome what the router does about the skew, capitalized, after the arrow
     * @param skewMs how far the peer's clock sits from ours, in ms, signed as measured
     * @param peerSegs the peer, each segment already in its house form - a truncated
     *                 hash in brackets, or the peer's labelled form
     * @return the row, its segments packed onto as few lines as the column allows
     * @since 0.9.72+
     */
    static String skewRow(String what, String outcome, long skewMs, String... peerSegs) {
        boolean peerBehind = skewMs < 0;
        String[] segs = new String[peerSegs.length + 1];
        segs[0] = skewWords(Math.abs(skewMs), peerBehind);
        System.arraycopy(peerSegs, 0, segs, 1, peerSegs.length);
        return Log.packRow("[SSU] " + what + " clock skew too large -> " + outcome, segs);
    }

    /**
     * <p>The peer-test response code in words with the raw byte beside it for
     * grepping, the form every record that names a code uses.
     *
     * @param code the response code from a PeerTest message
     * @return the words and the number, never null
     * @since 0.9.72+
     */
    static String testCodeLabel(int code) {
        String words = testCodeToString(code);
        return (words != null ? words : "Not a defined code") + " (" + code + ')';
    }

    /**
     * <p>The words for a relay (hole punch) response code, or null for a value this
     * router does not define. See {@link #testCodeToString(int)} for why the code
     * has to travel with its words.
     *
     * @param code the response code from a RelayResponse block
     * @return the reason in words, or null if this code is not one we define
     * @since 0.9.72+
     */
    static String relayCodeToString(int code) {
        switch (code) {
            case RELAY_ACCEPT:                        return "Accepted";
            case RELAY_REJECT_BOB_UNSPEC:             return "Rejected by the relay, no reason given";
            case RELAY_REJECT_BOB_BANNED_CHARLIE:     return "Rejected by the relay, target is banned";
            case RELAY_REJECT_BOB_LIMIT:              return "Rejected by the relay, relay limit reached";
            case RELAY_REJECT_BOB_SIGFAIL:            return "Rejected by the relay, signature failed";
            case RELAY_REJECT_BOB_NO_TAG:             return "Rejected by the relay, no relay tag found";
            case RELAY_REJECT_BOB_UNKNOWN_ALICE:      return "Rejected by the relay, unknown requester";
            case RELAY_REJECT_CHARLIE_UNSPEC:         return "Rejected by the introducer, no reason given";
            case RELAY_REJECT_CHARLIE_ADDRESS:        return "Rejected by the introducer, address mismatch";
            case RELAY_REJECT_CHARLIE_LIMIT:          return "Rejected by the introducer, introduction limit reached";
            case RELAY_REJECT_CHARLIE_SIGFAIL:        return "Rejected by the introducer, signature failed";
            case RELAY_REJECT_CHARLIE_CONNECTED:      return "Rejected by the introducer, already connected";
            case RELAY_REJECT_CHARLIE_BANNED:         return "Rejected by the introducer, peer is banned";
            case RELAY_REJECT_CHARLIE_UNKNOWN_ALICE:  return "Rejected by the introducer, unknown requester";
            default:                                  return null;
        }
    }

    /**
     * <p>The relay response code in words with the raw byte beside it for grepping.
     *
     * @param code the response code from a RelayResponse block
     * @return the words and the number, never null
     * @since 0.9.72+
     */
    static String relayCodeLabel(int code) {
        String words = relayCodeToString(code);
        return (words != null ? words : "Not a defined code") + " (" + code + ')';
    }

    /** <p>Unspecified reason. */
    public static final int REASON_UNSPEC = 0;
    /** <p>Termination requested by remote. */
    public static final int REASON_TERMINATION = 1;
    /** <p>Connection timeout. */
    public static final int REASON_TIMEOUT = 2;
    /** <p>Router shutting down. */
    public static final int REASON_SHUTDOWN = 3;
    /** <p>AEAD verification failure. */
    public static final int REASON_AEAD = 4;
    /** <p>Options parameter mismatch. */
    public static final int REASON_OPTIONS = 5;
    /** <p>Signature type error or mismatch. */
    public static final int REASON_SIGTYPE = 6;
    /** <p>Clock skew exceeds tolerance. */
    public static final int REASON_SKEW = 7;
    /** <p>Invalid padding. */
    public static final int REASON_PADDING = 8;
    /** <p>Framing protocol error. */
    public static final int REASON_FRAMING = 9;
    /** <p>Payload data error. */
    public static final int REASON_PAYLOAD = 10;
    /** <p>Error in session request message. */
    public static final int REASON_MSG1 = 11;
    /** <p>Error in session created message. */
    public static final int REASON_MSG2 = 12;
    /** <p>Error in session confirmed message. */
    public static final int REASON_MSG3 = 13;
    /** <p>Frame acknowledgment timeout. */
    public static final int REASON_FRAME_TIMEOUT = 14;
    /** <p>Signature verification failed. */
    public static final int REASON_SIGFAIL = 15;
    /** <p>Session key mismatch. */
    public static final int REASON_S_MISMATCH = 16;
    /** <p>Peer is banned. */
    public static final int REASON_BANNED = 17;
    /** <p>Token validation error. */
    public static final int REASON_TOKEN = 18;
    /** <p>Resource limits exceeded. */
    public static final int REASON_LIMITS = 19;
    /** <p>Protocol version mismatch. */
    public static final int REASON_VERSION = 20;
    /** <p>Network ID mismatch. */
    public static final int REASON_NETID = 21;
    /** <p>Session was replaced by a new connection. */
    public static final int REASON_REPLACED = 22;

    /**
     * <p>Convert a termination reason code to a human-readable string.
     *
     * @param code one of the REASON_* constants
     * @return a short phrase naming the termination reason, or a string naming the
     * unknown code when it is not one of the REASON_* constants
     */
    public static String terminationCodeToString(int code) {
        switch (code) {
            case REASON_UNSPEC:          return "Unspecified reason";
            case REASON_TERMINATION:     return "Termination requested";
            case REASON_TIMEOUT:         return "Timeout occurred";
            case REASON_SHUTDOWN:        return "Shutdown in progress";
            case REASON_AEAD:            return "AEAD verification failure";
            case REASON_OPTIONS:         return "Options mismatch";
            case REASON_SIGTYPE:         return "Signature type error";
            case REASON_SKEW:            return "Clock skew too large";
            case REASON_PADDING:         return "Padding error";
            case REASON_FRAMING:         return "Framing error";
            case REASON_PAYLOAD:         return "Payload error";
            case REASON_MSG1:            return "Message 1 error";
            case REASON_MSG2:            return "Message 2 error";
            case REASON_MSG3:            return "Message 3 error";
            case REASON_FRAME_TIMEOUT:   return "Frame timeout";
            case REASON_SIGFAIL:         return "Signature verification failed";
            case REASON_S_MISMATCH:      return "Session mismatch";
            case REASON_BANNED:          return "Banned";
            case REASON_TOKEN:           return "Token error";
            case REASON_LIMITS:          return "Resource limits exceeded";
            case REASON_VERSION:         return "Protocol version mismatch";
            case REASON_NETID:           return "Network ID mismatch";
            case REASON_REPLACED:        return "Session replaced";
            default:                     return "Unknown termination reason: " + code;
        }
    }

    /**
     * <p>The same reason code, named as the object a tally counts rather than as a
     * sentence about what happened.
     * <p>{@link #terminationCodeToString(int)} writes the reason for a row about one
     * block, where a sentence is what the reader needs: "Sending termination ->
     * Resource limits exceeded". The tally row counts a minute of blocks by reason, and
     * a sentence used as a tally key puts a colon where the sentence has already ended -
     * the live rows read "Timeout occurred: 143 * Resource limits exceeded: 5", and the
     * reader cannot tell what 143 counts. A house tally names the object it counts
     * ("Peers: 12"), so these keys are plural noun phrases, and being shorter they also
     * let more reasons be named before the row has to collapse the rest.
     *
     * @param code one of the REASON_* constants
     * @return a short plural phrase naming the terminations of that kind, never null and
     *         never containing a colon
     * @since 0.9.72+
     */
    public static String terminationCodeToTallyKey(int code) {
        switch (code) {
            case REASON_UNSPEC:          return "Unspecified reasons";
            case REASON_TERMINATION:     return "Requested terminations";
            case REASON_TIMEOUT:         return "Timeouts";
            case REASON_SHUTDOWN:        return "Peer shutdowns";
            case REASON_AEAD:            return "AEAD failures";
            case REASON_OPTIONS:         return "Options mismatches";
            case REASON_SIGTYPE:         return "Signature type errors";
            case REASON_SKEW:            return "Clock skews";
            case REASON_PADDING:         return "Padding errors";
            case REASON_FRAMING:         return "Framing errors";
            case REASON_PAYLOAD:         return "Payload errors";
            case REASON_MSG1:            return "Message 1 errors";
            case REASON_MSG2:            return "Message 2 errors";
            case REASON_MSG3:            return "Message 3 errors";
            case REASON_FRAME_TIMEOUT:   return "Frame timeouts";
            case REASON_SIGFAIL:         return "Signature failures";
            case REASON_S_MISMATCH:      return "Session mismatches";
            case REASON_BANNED:          return "Bans";
            case REASON_TOKEN:           return "Token errors";
            case REASON_LIMITS:          return "Resource-limit refusals";
            case REASON_VERSION:         return "Version mismatches";
            case REASON_NETID:           return "Network ID mismatches";
            case REASON_REPLACED:        return "Replaced sessions";
            default:                     return "Unknown reasons";
        }
    }

    /** <p>Utility class, not intended for instantiation. */
    private SSU2Util() { /* no-op */ }

    /**
     * <p>32 byte output, ZEROLEN data.
     *
     * @param ctx the application context, providing the HMAC generator
     * @param key the input keying material
     * @param info the ASCII info string identifying this derivation, "" if none
     * @return a newly allocated 32-byte output array
     */
    public static byte[] hkdf(I2PAppContext ctx, byte[] key, String info) {
        HKDF hkdf = new HKDF(ctx);
        byte[] rv = new byte[32];
        hkdf.calculate(key, ZEROLEN, info, rv);
        return rv;
    }

    /**
     * <p>Make the data for the peer test block.
     *
     * @param ctx the application context, for the clock and DSA service
     * @param h to be included in sig, not included in data
     * @param h2 may be null, to be included in sig, not included in data
     * @param role accepted but never read; any value is ignored
     * @param nonce the peer's nonce, written into the signed data
     * @param ip may be null
     * @param port the peer's UDP port number, written into the data only if ip is non-null
     * @param spk the signing key
     * @return null on failure
     */
    public static byte[] createPeerTestData(I2PAppContext ctx, Hash h, Hash h2,
                                            PeerTestState.Role role, long nonce, byte[] ip, int port,
                                            SigningPrivateKey spk) {
        int datalen = 12 + (ip != null ? ip.length : 0);
        byte[] data = new byte[datalen + spk.getType().getSigLen()];
        data[0] = PROTOCOL_VERSION;
        DataHelper.toLong(data, 1, 4, nonce);
        DataHelper.toLong(data, 5, 4, ctx.clock().now() / 1000);
        int iplen = (ip != null) ? ip.length : 0;
        data[RELAY_DATA_ADDR_LEN_OFFSET] = (byte) (ip != null ? iplen + RELAY_DATA_PORT_LEN : 0);
        if (ip != null) {
            DataHelper.toLong(data, RELAY_DATA_PORT_OFFSET, RELAY_DATA_PORT_LEN, port);
            System.arraycopy(ip, 0, data, RELAY_DATA_IP_OFFSET, iplen);
        }
        Signature sig = sign(ctx, PEER_TEST_PROLOGUE, h, h2, data, datalen, spk);
        if (sig == null)
            return null;
        byte[] s = sig.getData();
        System.arraycopy(s, 0, data, datalen, s.length);
        return data;
    }

    /**
     * <p>Make the data for the relay request block.
     *
     * @param ctx the application context, for the clock and DSA service
     * @param h Bob hash to be included in sig, not included in data
     * @param h2 Charlie hash to be included in sig, not included in data
     * @param nonce the request nonce to echo in the signed data
     * @param tag the request's per-tunnel tag, written into the signed data
     * @param ip non-null
     * @param port the OBEP's UDP port number
     * @param spk the signing key
     * @return null on failure
     * @since 0.9.55
     */
    public static byte[] createRelayRequestData(I2PAppContext ctx, Hash h, Hash h2,
                                                long nonce, long tag, byte[] ip, int port,
                                                SigningPrivateKey spk) {
        int datalen = 16 + ip.length;
        byte[] data = new byte[datalen];
        DataHelper.toLong(data, 0, 4, nonce);
        DataHelper.toLong(data, 4, 4, tag);
        DataHelper.toLong(data, 8, 4, ctx.clock().now() / 1000);
        data[12] = 2;  // version
        data[13] = (byte) (ip.length + 2);
        DataHelper.toLong(data, 14, 2, port);
        System.arraycopy(ip, 0, data, 16, ip.length);
        Signature sig = sign(ctx, RELAY_REQUEST_PROLOGUE, h, h2, data, datalen, spk);
        if (sig == null)
            return null;
        int len = 1 + datalen + spk.getType().getSigLen();
        byte[] rv = new byte[len];
        System.arraycopy(data, 0, rv, 1, data.length);
        byte[] s = sig.getData();
        System.arraycopy(s, 0, rv, 1 + datalen, s.length);
        return rv;
    }

    /**
     * <p>The trailing 8-byte token in a signed relay response with a
     * zero code. When present it is appended after the signature.
     *
     * @since 0.9.71
     */
    public static final int RELAY_RESPONSE_TOKEN_LEN = 8;

    /**
     * <p>IPv4 address length in bytes.
     *
     * @since 0.9.71
     */
    public static final int IPV4_LEN = 4;

    /**
     * <p>IPv6 address length in bytes.
     *
     * @since 0.9.71
     */
    public static final int IPV6_LEN = 16;

    /**
     * <p>Length of the port field in the relay/peer-test address block.
     *
     * @since 0.9.71
     */
    public static final int RELAY_DATA_PORT_LEN = 2;

    /**
     * <p>Offset of the version byte in relay response / peer test data.
     *
     * @since 0.9.71
     */
    public static final int RELAY_DATA_VERSION_OFFSET = 8;

    /**
     * <p>Offset of the address length byte in relay response / peer test data.
     * The byte encodes the IP address length plus the port field length.
     *
     * @since 0.9.71
     */
    public static final int RELAY_DATA_ADDR_LEN_OFFSET = 9;

    /**
     * <p>Offset of the 2-byte port in relay response / peer test data.
     *
     * @since 0.9.71
     */
    public static final int RELAY_DATA_PORT_OFFSET = 10;

    /**
     * <p>Offset of the IP address bytes in relay response / peer test data.
     *
     * @since 0.9.71
     */
    public static final int RELAY_DATA_IP_OFFSET = 12;

    /**
     * <p>The encoded address length value in relay response / peer test data
     * for an IPv4 address.
     *
     * @since 0.9.71
     */
    public static final int RELAY_DATA_ADDR_LEN_IPV4 = IPV4_LEN + RELAY_DATA_PORT_LEN;

    /**
     * <p>The encoded address length value in relay response / peer test data
     * for an IPv6 address.
     *
     * @since 0.9.71
     */
    public static final int RELAY_DATA_ADDR_LEN_IPV6 = IPV6_LEN + RELAY_DATA_PORT_LEN;

    /**
     * <p>Parse the encoded address length byte out of relay response / peer test data.
     * The byte encodes the IP address length plus the port field length.
     *
     * @param data the data after the signature
     * @return the encoded address length
     * @since 0.9.71
     */
    public static int getRelayDataAddrLen(byte[] data) {
        return data[RELAY_DATA_ADDR_LEN_OFFSET] & 0xff;
    }

    /**
     * <p>Is the given encoded address length valid (IPv4 or IPv6)?
     *
     * @param addrLen the encoded address length
     * @return true if valid
     * @since 0.9.71
     */
    public static boolean isValidRelayDataAddrLen(int addrLen) {
        return addrLen == RELAY_DATA_ADDR_LEN_IPV4 || addrLen == RELAY_DATA_ADDR_LEN_IPV6;
    }

    /**
     * <p>Parse the 2-byte port out of relay response / peer test data.
     *
     * @param data the data after the signature
     * @return the 16-bit UDP port number decoded from the 2-byte field
     * @since 0.9.71
     */
    public static int getRelayDataPort(byte[] data) {
        return (int) DataHelper.fromLong(data, RELAY_DATA_PORT_OFFSET, RELAY_DATA_PORT_LEN);
    }

    /**
     * <p>Parse the IP address out of relay response / peer test data.
     *
     * @param data the data after the signature
     * @param addrLen the encoded address length
     * @return the IP address bytes
     * @since 0.9.71
     */
    public static byte[] getRelayDataIP(byte[] data, int addrLen) {
        byte[] ip = new byte[addrLen - RELAY_DATA_PORT_LEN];
        System.arraycopy(data, RELAY_DATA_IP_OFFSET, ip, 0, ip.length);
        return ip;
    }

    /**
     * <p>Parse the trailing token out of the relay response signed data.
     *
     * @param data the signed data
     * @return the 8-byte relay token value carried in the trailer
     * @throws ArrayIndexOutOfBoundsException if the token is not present
     * @since 0.9.71
     */
    public static long getRelayResponseToken(byte[] data) {
        return DataHelper.fromLong8(data, data.length - RELAY_RESPONSE_TOKEN_LEN);
    }

    /**
     * <p>Trim the trailing token off the relay response signed data,
     * returning the portion that was signed.
     *
     * @param data the signed data
     * @return the data without the trailing token
     * @since 0.9.71
     */
    public static byte[] trimRelayResponseToken(byte[] data) {
        return Arrays.copyOfRange(data, 0, data.length - RELAY_RESPONSE_TOKEN_LEN);
    }

    /**
     * <p>Make the data for the relay response block.
     *
     * @param ctx the application context, for the clock and DSA service
     * @param h Bob hash to be included in sig, not included in data
     * @param code the termination code, written into the first payload byte
     * @param nonce the request nonce to echo in the signed data
     * @param ip may be null
     * @param port the UDP port number if ip is null
     * @param spk the signing key
     * @param token if nonzero, append it
     * @return null on failure
     * @since 0.9.55
     */
    public static byte[] createRelayResponseData(I2PAppContext ctx, Hash h, int code,
                                                 long nonce, byte[] ip, int port,
                                                 SigningPrivateKey spk, long token) {
        int datalen = 10;
        if (ip != null)
            datalen += RELAY_DATA_PORT_LEN + ip.length;
        byte[] data = new byte[datalen];
        DataHelper.toLong(data, 0, 4, nonce);
        DataHelper.toLong(data, 4, 4, ctx.clock().now() / 1000);
        data[RELAY_DATA_VERSION_OFFSET] = PROTOCOL_VERSION;
        if (ip != null) {
            data[RELAY_DATA_ADDR_LEN_OFFSET] = (byte) (ip.length + RELAY_DATA_PORT_LEN);
            DataHelper.toLong(data, RELAY_DATA_PORT_OFFSET, RELAY_DATA_PORT_LEN, port);
            System.arraycopy(ip, 0, data, RELAY_DATA_IP_OFFSET, ip.length);
        } else {
            // data[RELAY_DATA_ADDR_LEN_OFFSET] = 0;
        }
        Signature sig = sign(ctx, RELAY_RESPONSE_PROLOGUE, h, null, data, datalen, spk);
        if (sig == null)
            return null;
        int len = 2 + datalen + spk.getType().getSigLen();
        if (token != 0)
            len += RELAY_RESPONSE_TOKEN_LEN;
        byte[] rv = new byte[len];
        rv[1] = (byte) code;
        System.arraycopy(data, 0, rv, 2, data.length);
        byte[] s = sig.getData();
        System.arraycopy(s, 0, rv, 2 + datalen, s.length);
        if (token != 0)
            DataHelper.toLong8(rv, 2 + datalen + s.length, token);
        return rv;
    }

    /**
     * <p>Sign the relay or peer test data, using
     * the prologue and hash as the initial data,
     * and then the provided data.
     *
     * @param ctx the application context, providing the DSA service
     * @param prologue the protocol-specific prologue prepended to the signed buffer
     * @param h to be included in sig, not included in data
     * @param h2 may be null, to be included in sig, not included in data
     * @param data if desired, leave room at end for sig
     * @param datalen the length of the data to be signed
     * @param spk the signing key
     * @return null on failure
     */
    public static Signature sign(I2PAppContext ctx, byte[] prologue, Hash h, Hash h2,
                                 byte[] data, int datalen, SigningPrivateKey spk) {
        int len = prologue.length + Hash.HASH_LENGTH + datalen;
        if (h2 != null)
            len += Hash.HASH_LENGTH;
        byte[] buf = new byte[len];
        System.arraycopy(prologue, 0, buf, 0, prologue.length);
        System.arraycopy(h.getData(), 0, buf, prologue.length, Hash.HASH_LENGTH);
        int off = prologue.length + Hash.HASH_LENGTH;
        if (h2 != null) {
            System.arraycopy(h2.getData(), 0, buf, off, Hash.HASH_LENGTH);
            off += Hash.HASH_LENGTH;
        }
        System.arraycopy(data, 0, buf, off, datalen);
        return ctx.dsa().sign(buf, spk);
    }

    /**
     * <p>Validate the signed relay or peer test data, using
     * the prologue and hash as the initial data,
     * and then the provided data which ends with a signature of the specified type.
     *
     * @param ctx the application context, providing the DSA service
     * @param prologue the protocol-specific prologue prepended to the verified buffer
     * @param h Bob hash prepended to the verified buffer; a null value fails validation
     * @param h2 may be null
     * @param data not including relay response token
     * @param spk the key the appended signature was made with
     * @return true if the trailing signature of data verifies against the key
     */
    public static boolean validateSig(I2PAppContext ctx, byte[] prologue, Hash h, Hash h2, byte[] data, SigningPublicKey spk) {
        if (h == null) return false;
        SigType type = spk.getType();
        int siglen = type.getSigLen();
        int len = prologue.length + Hash.HASH_LENGTH + data.length - siglen;
        if (h2 != null)
            len += Hash.HASH_LENGTH;
        byte[] buf = new byte[len];
        System.arraycopy(prologue, 0, buf, 0, prologue.length);
        System.arraycopy(h.getData(), 0, buf, prologue.length, Hash.HASH_LENGTH);
        int off = prologue.length + Hash.HASH_LENGTH;
        if (h2 != null) {
            System.arraycopy(h2.getData(), 0, buf, off, Hash.HASH_LENGTH);
            off += Hash.HASH_LENGTH;
        }
        System.arraycopy(data, 0, buf, off, data.length - siglen);
        byte[] bsig = new byte[siglen];
        System.arraycopy(data, data.length - siglen, bsig, 0, siglen);
        Signature sig = new Signature(type, bsig);
        return ctx.dsa().verifySignature(sig, buf, spk);
    }
}

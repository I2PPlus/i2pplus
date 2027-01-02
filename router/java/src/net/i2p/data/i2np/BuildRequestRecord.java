package net.i2p.data.i2np;

import com.southernstorm.noise.protocol.HandshakeState;
import com.southernstorm.noise.protocol.NoiseInit;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Properties;
import net.i2p.I2PAppContext;
import net.i2p.crypto.EncType;
import net.i2p.crypto.HKDF;
import net.i2p.crypto.KeyFactory;
import net.i2p.data.Base64;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;
import net.i2p.data.SessionKey;
import net.i2p.router.RouterContext;
import net.i2p.router.crypto.ratchet.RatchetSessionTag;
import net.i2p.router.networkdb.kademlia.MessageWrapper.OneTimeSession;
import net.i2p.util.Log;

/**
 * <p>A tunnel build request record, in one of three formats: the 222-byte
 * ElGamal format, the 464-byte ECIES long format, and the 154-byte ECIES short
 * format. Proposals 152 and 157 specify the two ECIES formats.
 * <p>
 * Two formats were supported as of 0.9.48, three as of 0.9.51.
 * <p>
 * None of the readXXX() calls are cached. For efficiency,
 * they should only be called once.
 * <p>
 * The drawing is the record as it travels and as the hop sees it: the outer
 * wrapper is the same shape in all three formats and always 528 bytes on the
 * wire, and only what the shaded box decrypts to differs. The tables below give
 * the exact offsets of every field in each format.
 * <figure class="diagram">
 * <svg class="dgm" viewBox="0 0 940 214" role="img" aria-labelledby="buildrec-title buildrec-desc" xmlns="http://www.w3.org/2000/svg" style="min-width:940px">
 * <title id="buildrec-title">A tunnel build request, wrapped and unwrapped</title>
 * <desc id="buildrec-desc">On the wire, the hop's hash, key block, encrypted record and MAC.
 * Decrypted, the record names this hop and the next, the keys for each layer, and the
 * flags, times and options. Widths are not to scale.</desc>
 * <defs>
 * <marker id="buildrec-head" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse"><path class="dgm-head" d="M 0 0 L 10 5 L 0 10 z"/></marker>
 * </defs>
 * <text class="dgm-heading" x="24" y="26">The record on the wire, and what the hop reads</text>
 * <g class="dgm-arrow">
 * <line x1="620" y1="100" x2="620" y2="128" marker-end="url(#buildrec-head)"/>
 * </g>
 * <text class="dgm-label" x="620" y="119" text-anchor="middle">DECRYPTS TO</text>
 * <rect class="dgm-store" x="24" y="44" width="140" height="56" rx="6"/>
 * <text class="dgm-name" x="94" y="66" text-anchor="middle">hop hash</text>
 * <text class="dgm-sub" x="94" y="84" text-anchor="middle">16 B, truncated</text>
 * <rect class="dgm-store" x="172" y="44" width="250" height="56" rx="6"/>
 * <text class="dgm-name" x="297" y="66" text-anchor="middle">ephemeral key</text>
 * <text class="dgm-sub" x="297" y="84" text-anchor="middle">32 B X25519, or 512 B ElGamal</text>
 * <rect class="dgm-focal" x="430" y="44" width="380" height="56" rx="6"/>
 * <text class="dgm-name" x="620" y="66" text-anchor="middle">ciphertext</text>
 * <text class="dgm-sub" x="620" y="84" text-anchor="middle">ChaCha20, or AES-256-CBC</text>
 * <rect class="dgm-store" x="818" y="44" width="98" height="56" rx="6"/>
 * <text class="dgm-name" x="867" y="66" text-anchor="middle">MAC</text>
 * <text class="dgm-sub" x="867" y="84" text-anchor="middle">16 B Poly1305</text>
 * <rect class="dgm-node" x="24" y="134" width="140" height="56" rx="6"/>
 * <text class="dgm-name" x="94" y="156" text-anchor="middle">tunnel IDs</text>
 * <text class="dgm-sub" x="94" y="174" text-anchor="middle">this hop, next hop</text>
 * <rect class="dgm-node" x="172" y="134" width="180" height="56" rx="6"/>
 * <text class="dgm-name" x="262" y="156" text-anchor="middle">next router</text>
 * <text class="dgm-sub" x="262" y="174" text-anchor="middle">32 B identity hash</text>
 * <rect class="dgm-node" x="360" y="134" width="200" height="56" rx="6"/>
 * <text class="dgm-name" x="460" y="156" text-anchor="middle">layer keys</text>
 * <text class="dgm-sub" x="460" y="174" text-anchor="middle">explicit, or derived</text>
 * <rect class="dgm-node" x="568" y="134" width="180" height="56" rx="6"/>
 * <text class="dgm-name" x="658" y="156" text-anchor="middle">reply keys</text>
 * <text class="dgm-sub" x="658" y="174" text-anchor="middle">explicit, or derived</text>
 * <rect class="dgm-node" x="756" y="134" width="160" height="56" rx="6"/>
 * <text class="dgm-name" x="836" y="156" text-anchor="middle">flags</text>
 * <text class="dgm-sub" x="836" y="174" text-anchor="middle">times, msg id, options</text>
 * </svg>
 * </figure>
 * <p>
 * Original ElGamal format:
 * <p>
 * Holds the unencrypted 222-byte tunnel request record,
 * with a constructor for ElGamal decryption and a method for ElGamal encryption.
 * Iterative AES encryption/decryption is done elsewhere.
 * <table class="doc-table">
 * <caption>ElGamal cleartext, 222 bytes</caption>
 * <thead><tr><th>Bytes</th><th>Field</th></tr></thead>
 * <tbody>
 * <tr><td>0-3</td><td>tunnel ID to receive messages as</td></tr>
 * <tr><td>4-35</td><td>local router identity hash, unused and with no accessor here</td></tr>
 * <tr><td>36-39</td><td>next tunnel ID</td></tr>
 * <tr><td>40-71</td><td>next router identity hash</td></tr>
 * <tr><td>72-103</td><td>AES-256 tunnel layer key</td></tr>
 * <tr><td>104-135</td><td>AES-256 tunnel IV key</td></tr>
 * <tr><td>136-167</td><td>AES-256 reply key</td></tr>
 * <tr><td>168-183</td><td>reply IV</td></tr>
 * <tr><td>184</td><td>flags</td></tr>
 * <tr><td>185-188</td><td>request time, in hours since the epoch</td></tr>
 * <tr><td>189-192</td><td>next message ID</td></tr>
 * <tr><td>193-221</td><td>uninterpreted, random padding</td></tr>
 * </tbody>
 * </table>
 * <table class="doc-table">
 * <caption>ElGamal on the wire, 528 bytes</caption>
 * <thead><tr><th>Bytes</th><th>Field</th></tr></thead>
 * <tbody>
 * <tr><td>0-15</td><td>first 16 bytes of the hop's router hash</td></tr>
 * <tr><td>16-527</td><td>ElGamal encrypted block, discarding zero bytes at elg[0] and elg[257]</td></tr>
 * </tbody>
 * </table>
 * <p>
 * ECIES long record format, ref: proposal 152:
 * <p>
 * Holds the unencrypted 464-byte tunnel request record,
 * with a constructor for ECIES decryption and a method for ECIES encryption.
 * Iterative AES encryption/decryption is done elsewhere.
 * <table class="doc-table">
 * <caption>ECIES long cleartext, 464 bytes</caption>
 * <thead><tr><th>Bytes</th><th>Field</th></tr></thead>
 * <tbody>
 * <tr><td>0-3</td><td>tunnel ID to receive messages as, nonzero</td></tr>
 * <tr><td>4-7</td><td>next tunnel ID, nonzero</td></tr>
 * <tr><td>8-39</td><td>next router identity hash</td></tr>
 * <tr><td>40-71</td><td>AES-256 tunnel layer key</td></tr>
 * <tr><td>72-103</td><td>AES-256 tunnel IV key</td></tr>
 * <tr><td>104-135</td><td>AES-256 reply key</td></tr>
 * <tr><td>136-151</td><td>AES-256 reply IV</td></tr>
 * <tr><td>152</td><td>flags</td></tr>
 * <tr><td>153-155</td><td>more flags, unused, set to 0 for compatibility</td></tr>
 * <tr><td>156-159</td><td>request time, in minutes since the epoch, rounded down</td></tr>
 * <tr><td>160-163</td><td>request expiration, in seconds since creation</td></tr>
 * <tr><td>164-167</td><td>next message ID</td></tr>
 * <tr><td>168-x</td><td>tunnel build options (Mapping)</td></tr>
 * <tr><td>x-x</td><td>other data as implied by the flags or options</td></tr>
 * <tr><td>x-463</td><td>random padding</td></tr>
 * </tbody>
 * </table>
 * <table class="doc-table">
 * <caption>ECIES long on the wire, 528 bytes</caption>
 * <thead><tr><th>Bytes</th><th>Field</th></tr></thead>
 * <tbody>
 * <tr><td>0-15</td><td>hop's truncated identity hash</td></tr>
 * <tr><td>16-47</td><td>sender's ephemeral X25519 public key</td></tr>
 * <tr><td>48-511</td><td>ChaCha20 encrypted BuildRequestRecord</td></tr>
 * <tr><td>512-527</td><td>Poly1305 MAC</td></tr>
 * </tbody>
 * </table>
 * <p>
 * ECIES short record format, ref: proposal 157:
 * <p>
 * Holds the unencrypted 154-byte tunnel request record,
 * with a constructor for ECIES decryption and a method for ECIES encryption.
 * Iterative AES encryption/decryption is done elsewhere.
 * <table class="doc-table">
 * <caption>ECIES short cleartext, 154 bytes</caption>
 * <thead><tr><th>Bytes</th><th>Field</th></tr></thead>
 * <tbody>
 * <tr><td>0-3</td><td>tunnel ID to receive messages as, nonzero</td></tr>
 * <tr><td>4-7</td><td>next tunnel ID, nonzero</td></tr>
 * <tr><td>8-39</td><td>next router identity hash</td></tr>
 * <tr><td>40</td><td>flags</td></tr>
 * <tr><td>41-42</td><td>more flags, unused, set to 0 for compatibility</td></tr>
 * <tr><td>43</td><td>layer encryption type</td></tr>
 * <tr><td>44-47</td><td>request time, in minutes since the epoch, rounded down</td></tr>
 * <tr><td>48-51</td><td>request expiration, in seconds since creation</td></tr>
 * <tr><td>52-55</td><td>next message ID</td></tr>
 * <tr><td>56-x</td><td>tunnel build options (Mapping)</td></tr>
 * <tr><td>x-x</td><td>other data as implied by the flags or options</td></tr>
 * <tr><td>x-153</td><td>random padding</td></tr>
 * </tbody>
 * </table>
 * <p>
 * No key appears in the short cleartext at all. The layer, IV, reply and garlic
 * keys are derived by HKDF from the ECIES shared secret, with a distinct info
 * label per key, so the 304 bytes the long format spends carrying them are
 * recovered for options and padding.
 * <table class="doc-table">
 * <caption>ECIES short on the wire, 218 bytes</caption>
 * <thead><tr><th>Bytes</th><th>Field</th></tr></thead>
 * <tbody>
 * <tr><td>0-15</td><td>hop's truncated identity hash</td></tr>
 * <tr><td>16-47</td><td>sender's ephemeral X25519 public key</td></tr>
 * <tr><td>48-201</td><td>ChaCha20 encrypted BuildRequestRecord</td></tr>
 * <tr><td>202-217</td><td>Poly1305 MAC</td></tr>
 * </tbody>
 * </table>
 *
 */
public class BuildRequestRecord {
    /** <p>The raw record data. */
    private final byte[] _data;
    /** <p>True if ECIES format, false if ElGamal. */
    private final boolean _isEC;
    /** <p>ChaCha reply key for ECIES. */
    private SessionKey _chachaReplyKey;
    /** <p>ChaCha reply AD for ECIES. */
    private byte[] _chachaReplyAD;
    /** <p>Derived layer key for short records. */
    private SessionKey _derivedLayerKey;
    /** <p>Derived IV key for short records. */
    private SessionKey _derivedIVKey;
    /** <p>Derived garlic keys for short OBEP records. */
    private OneTimeSession _derivedGarlicKeys;

    /**
     * <p>If set in the flag byte, any peer may send a message into this tunnel, but if
     * not set, only the current predecessor may send messages in.  This is only set on
     * an inbound tunnel gateway.
     */
    private static final int FLAG_UNRESTRICTED_PREV = (1 << 7);
    /**
     * <p>If set in the flag byte, this is an outbound tunnel endpoint, which means that
     * there is no 'next hop' and that the next hop fields contain the tunnel to which the
     * reply message should be sent.
     */
    private static final int FLAG_OUTBOUND_ENDPOINT = (1 << 6);

    /** <p>IV size in bytes. */
    public static final int IV_SIZE = 16;
    /** <p>We show 16 bytes of the peer hash outside the elGamal block. */
    public static final int PEER_SIZE = 16;
    /** <p>Default life of the record - 10 minutes, stored in seconds. */
    private static final int DEFAULT_EXPIRATION_SECONDS = 10*60;
    /** <p>Length of an X25519 public key, in bytes. */
    private static final int EC_LEN = EncType.ECIES_X25519.getPubkeyLen();
    /** <p>An all-zero key, for records that carry none. */
    private static final byte[] NULL_KEY = new byte[EC_LEN];

    /**
     * <p>Returns the raw record data.
     * @return 222 (ElG) or 464 (ECIES) bytes, non-null
     */
    public byte[] getData() { return _data; }

    /** <p>Offset for receive tunnel in ElGamal format. */
    private static final int OFF_RECV_TUNNEL = 0;
    /** <p>Offset for local identity hash in ElGamal format. */
    private static final int OFF_OUR_IDENT = OFF_RECV_TUNNEL + 4;
    /** <p>Offset for send tunnel in ElGamal format. */
    private static final int OFF_SEND_TUNNEL = OFF_OUR_IDENT + Hash.HASH_LENGTH;
    /** <p>Offset for send identity hash in ElGamal format. */
    private static final int OFF_SEND_IDENT = OFF_SEND_TUNNEL + 4;
    /** <p>Offset for layer key in ElGamal format. */
    private static final int OFF_LAYER_KEY = OFF_SEND_IDENT + Hash.HASH_LENGTH;
    /** <p>Offset for IV key in ElGamal format. */
    private static final int OFF_IV_KEY = OFF_LAYER_KEY + SessionKey.KEYSIZE_BYTES;
    /** <p>Offset for reply key in ElGamal format. */
    public static final int OFF_REPLY_KEY = OFF_IV_KEY + SessionKey.KEYSIZE_BYTES;
    /** <p>Offset for reply IV in ElGamal format. */
    private static final int OFF_REPLY_IV = OFF_REPLY_KEY + SessionKey.KEYSIZE_BYTES;
    /** <p>Offset for flags in ElGamal format. */
    private static final int OFF_FLAG = OFF_REPLY_IV + IV_SIZE;
    /** <p>Offset for request time in ElGamal format. */
    private static final int OFF_REQ_TIME = OFF_FLAG + 1;
    /** <p>Offset for send message ID in ElGamal format. */
    private static final int OFF_SEND_MSG_ID = OFF_REQ_TIME + 4;
    /** <p>Padding size for ElGamal format. */
    private static final int PADDING_SIZE = 29;
    /** <p>Record length for ElGamal format (222 bytes). */
    private static final int LENGTH = OFF_SEND_MSG_ID + 4 + PADDING_SIZE;

    /** <p>Offset for send tunnel in ECIES long format. */
    private static final int OFF_SEND_TUNNEL_EC = OFF_OUR_IDENT;
    /** <p>Offset for send identity hash in ECIES long format. */
    private static final int OFF_SEND_IDENT_EC = OFF_SEND_TUNNEL_EC + 4;
    /** <p>Offset for layer key in ECIES long format. */
    private static final int OFF_LAYER_KEY_EC = OFF_SEND_IDENT_EC + Hash.HASH_LENGTH;
    /** <p>Offset for IV key in ECIES long format. */
    private static final int OFF_IV_KEY_EC = OFF_LAYER_KEY_EC + SessionKey.KEYSIZE_BYTES;
    /** <p>Offset for reply key in ECIES long format. */
    public static final int OFF_REPLY_KEY_EC = OFF_IV_KEY_EC + SessionKey.KEYSIZE_BYTES;
    /** <p>Offset for reply IV in ECIES long format. */
    private static final int OFF_REPLY_IV_EC = OFF_REPLY_KEY_EC + SessionKey.KEYSIZE_BYTES;
    /** <p>Offset for flags in ECIES long format. */
    private static final int OFF_FLAG_EC = OFF_REPLY_IV_EC + IV_SIZE;
    /** <p>Offset for request time in ECIES long format. */
    private static final int OFF_REQ_TIME_EC = OFF_FLAG_EC + 4;
    /** <p>Offset for expiration in ECIES long format. */
    private static final int OFF_EXPIRATION = OFF_REQ_TIME_EC + 4;
    /** <p>Offset for send message ID in ECIES long format. */
    private static final int OFF_SEND_MSG_ID_EC = OFF_EXPIRATION + 4;
    /** <p>Offset for options in ECIES long format. */
    private static final int OFF_OPTIONS = OFF_SEND_MSG_ID_EC + 4;
    /** <p>Record length for ECIES long format (464 bytes). */
    private static final int LENGTH_EC = 464;
    /** <p>Maximum options length for ECIES long format. */
    private static final int MAX_OPTIONS_LENGTH = LENGTH_EC - OFF_OPTIONS;

    /** <p>Offset for flags in ECIES short format. */
    private static final int OFF_FLAG_EC_SHORT = OFF_SEND_IDENT_EC + Hash.HASH_LENGTH;
    /** <p>Offset for layer encryption type in ECIES short format. */
    private static final int OFF_LAYER_ENC_TYPE = OFF_FLAG_EC_SHORT + 3;
    /** <p>Offset for request time in ECIES short format. */
    private static final int OFF_REQ_TIME_EC_SHORT = OFF_LAYER_ENC_TYPE + 1;
    /** <p>Offset for expiration in ECIES short format. */
    private static final int OFF_EXPIRATION_SHORT = OFF_REQ_TIME_EC_SHORT + 4;
    /** <p>Offset for send message ID in ECIES short format. */
    private static final int OFF_SEND_MSG_ID_EC_SHORT = OFF_EXPIRATION_SHORT + 4;
    /** <p>Offset for options in ECIES short format. */
    private static final int OFF_OPTIONS_SHORT = OFF_SEND_MSG_ID_EC_SHORT + 4;
    /** <p>Record length for ECIES short format (154 bytes). */
    private static final int LENGTH_EC_SHORT = ShortTunnelBuildMessage.SHORT_RECORD_SIZE - (16 + 32 + 16);
    /** <p>Maximum options length for ECIES short format. */
    private static final int MAX_OPTIONS_LENGTH_SHORT = LENGTH_EC_SHORT - OFF_OPTIONS_SHORT;
    /** <p>Empty byte array for short record HKDF. */
    private static final byte[] ZEROLEN = new byte[0];
    /** <p>HKDF info string for reply key derivation. */
    private static final String INFO_1 = "SMTunnelReplyKey";
    /** <p>HKDF info string for layer key derivation. */
    private static final String INFO_2 = "SMTunnelLayerKey";
    /** <p>HKDF info string for IV key derivation. */
    private static final String INFO_3 = "TunnelLayerIVKey";
    /** <p>HKDF info string for garlic key and tag derivation. */
    private static final String INFO_4 = "RGarlicKeyAndTag";

    /** <p>Test mode flag. */
    private static final boolean TEST = false;
    /** <p>Test key factory. */
    private static KeyFactory TESTKF;

    /**
     * <p>Reads the tunnel ID this hop should receive messages on.
     * @return the tunnel ID
     */
    public long readReceiveTunnelId() {
        return DataHelper.fromLong(_data, OFF_RECV_TUNNEL, 4);
    }

    /**
     * <p>Reads the next hop's tunnel ID.
     * What tunnel ID the next hop receives messages on.  If this is the outbound tunnel endpoint,
     * this specifies the tunnel ID to which the reply should be sent.
     * @return the next tunnel ID
     */
    public long readNextTunnelId() {
        int off = _isEC ? OFF_SEND_TUNNEL_EC : OFF_SEND_TUNNEL;
        return DataHelper.fromLong(_data, off, 4);
    }

    /**
     * <p>Reads the next hop's identity hash.
     * Read the next hop from the record.  If this is the outbound tunnel endpoint, this specifies
     * the gateway to which the reply should be sent.
     * @return the next hop's identity hash, non-null
     */
    public Hash readNextIdentity() {
        int off = _isEC ? OFF_SEND_IDENT_EC : OFF_SEND_IDENT;
        return Hash.create(_data, off);
    }

    /**
     * <p>Reads the tunnel layer encryption key.
     * Tunnel layer encryption key that the current hop should use.
     * @return the session key for layer encryption
     */
    public SessionKey readLayerKey() {
        if (_data.length == LENGTH_EC_SHORT)
            return _derivedLayerKey;
        byte[] key = new byte[SessionKey.KEYSIZE_BYTES];
        int off = _isEC ? OFF_LAYER_KEY_EC : OFF_LAYER_KEY;
        System.arraycopy(_data, off, key, 0, SessionKey.KEYSIZE_BYTES);
        return new SessionKey(key);
    }

    /**
     * <p>Reads the tunnel IV encryption key.
     * Tunnel IV encryption key that the current hop should use.
     * @return the session key for IV encryption
     */
    public SessionKey readIVKey() {
        if (_data.length == LENGTH_EC_SHORT)
            return _derivedIVKey;
        byte[] key = new byte[SessionKey.KEYSIZE_BYTES];
        int off = _isEC ? OFF_IV_KEY_EC : OFF_IV_KEY;
        System.arraycopy(_data, off, key, 0, SessionKey.KEYSIZE_BYTES);
        return new SessionKey(key);
    }

    /**
     * <p>Reads the reply encryption key.
     * AES Session key that should be used to encrypt the reply.
     * Not to be used for short ECIES records; use the ChaChaReplyKey instead.
     * @return the session key for reply encryption
     * @throws IllegalStateException for short ECIES records
     */
    public SessionKey readReplyKey() {
        if (_isEC && _data.length == LENGTH_EC_SHORT)
            throw new IllegalStateException();
        byte[] key = new byte[SessionKey.KEYSIZE_BYTES];
        int off = _isEC ? OFF_REPLY_KEY_EC : OFF_REPLY_KEY;
        System.arraycopy(_data, off, key, 0, SessionKey.KEYSIZE_BYTES);
        return new SessionKey(key);
    }

    /**
     * <p>Reads the reply IV.
     * AES IV that should be used to encrypt the reply.
     * Not to be used for short ECIES records.
     * @return 16 bytes IV data
     * @throws IllegalStateException for short ECIES records
     */
    public byte[] readReplyIV() {
        if (_isEC && _data.length == LENGTH_EC_SHORT)
            throw new IllegalStateException();
        byte[] iv = new byte[IV_SIZE];
        int off = _isEC ? OFF_REPLY_IV_EC : OFF_REPLY_IV;
        System.arraycopy(_data, off, iv, 0, IV_SIZE);
        return iv;
    }

    /**
     * <p>Reads whether this hop is an inbound gateway.
     * The current hop is the inbound gateway.  If this is true, it means anyone can send messages to
     * this tunnel, but if it is false, only the current predecessor can.
     * @return true if inbound gateway, false otherwise
     */
    public boolean readIsInboundGateway() {
        int off = _isEC ? (_data.length == LENGTH_EC_SHORT ? OFF_FLAG_EC_SHORT : OFF_FLAG_EC)
                        : OFF_FLAG;
        return (_data[off] & FLAG_UNRESTRICTED_PREV) != 0;
    }

    /**
     * <p>Reads whether this hop is an outbound endpoint.
     * The current hop is the outbound endpoint.  If this is true, the next identity and next tunnel
     * fields refer to where the reply should be sent.
     * @return true if outbound endpoint, false otherwise
     */
    public boolean readIsOutboundEndpoint() {
        int off = _isEC ? (_data.length == LENGTH_EC_SHORT ? OFF_FLAG_EC_SHORT : OFF_FLAG_EC)
                        : OFF_FLAG;
        return (_data[off] & FLAG_OUTBOUND_ENDPOINT) != 0;
    }

    /**
     * <p>Reads the request time.
     * For ElGamal, time that the request was sent (ms), truncated to the nearest hour.
     * For ECIES, time that the request was sent (ms), truncated to the nearest minute.
     * This ignores leap seconds.
     * @return the request time in milliseconds
     */
    public long readRequestTime() {
        if (_isEC) {
            int off = _data.length == LENGTH_EC_SHORT ? OFF_REQ_TIME_EC_SHORT : OFF_REQ_TIME_EC;
            return DataHelper.fromLong(_data, off, 4) * (60 * 1000L);
        }
        return DataHelper.fromLong(_data, OFF_REQ_TIME, 4) * (60 * 60 * 1000L);
    }

    /**
     * <p>Reads the reply message ID.
     * What message ID should we send the request to the next hop with.  If this is the outbound tunnel endpoint,
     * this specifies the message ID with which the reply should be sent.
     * @return the reply message ID
     */
    public long readReplyMessageId() {
        int off = _isEC ? (_data.length == LENGTH_EC_SHORT ? OFF_SEND_MSG_ID_EC_SHORT : OFF_SEND_MSG_ID_EC)
                        : OFF_SEND_MSG_ID;
        return DataHelper.fromLong(_data, off, 4);
    }

    /**
     * <p>Reads the expiration time.
     * The expiration in milliseconds from now.
     * @return the expiration in milliseconds
     * @since 0.9.48
     */
    public long readExpiration() {
        if (!_isEC)
            return DEFAULT_EXPIRATION_SECONDS * 1000L;
        int off = _data.length == LENGTH_EC_SHORT ? OFF_EXPIRATION_SHORT : OFF_EXPIRATION;
        return DataHelper.fromLong(_data, off, 4) * 1000L;
    }

    /**
     * <p>Reads the tunnel build options.
     * ECIES only.
     * @return the properties, or null for ElGamal or on error
     * @since 0.9.48
     */
    public Properties readOptions() {
        if (!_isEC)
            return null;
        ByteArrayInputStream in;
        if (_data.length == LENGTH_EC_SHORT)
            in = new ByteArrayInputStream(_data, OFF_OPTIONS_SHORT, MAX_OPTIONS_LENGTH_SHORT);
        else
            in = new ByteArrayInputStream(_data, OFF_OPTIONS, MAX_OPTIONS_LENGTH);
        try {
            return DataHelper.readProperties(in, null);
        } catch (DataFormatException dfe) {
            return null;
        } catch (IOException ioe) {
            return null;
        }
    }

    /**
     * <p>Reads the layer encryption type.
     * ECIES short record only.
     * @return the encryption type (0-255), or 0 for ElGamal or ECIES long record
     * @since 0.9.51
     */
    public int readLayerEncryptionType() {
        if (_data.length == LENGTH_EC_SHORT)
            return _data[OFF_LAYER_ENC_TYPE] & 0xff;
        return 0;
    }

    /**
     * <p>Reads the garlic keys for OBEP.
     * ECIES short OBEP record only.
     * @return the garlic keys, or null for ElGamal or ECIES long record or non-OBEP
     * @since 0.9.51
     */
    public OneTimeSession readGarlicKeys() {
        return _derivedGarlicKeys;
    }

    /**
     * <p>Encrypts the record using ElGamal.
     * Encrypt the record to the specified peer.  The result is formatted as: <pre>
     * bytes 0-15: truncated SHA-256 of the current hop's identity (the toPeer parameter)
     * bytes 15-527: ElGamal-2048 encrypted block
     * </pre>
     * ElGamal only.
     * @param ctx the application context
     * @param toKey the public key to encrypt to
     * @param toPeer the peer's identity hash
     * @return the encrypted build record, non-null
     * @throws IllegalArgumentException if key type is not ElGamal
     */
    public EncryptedBuildRecord encryptRecord(I2PAppContext ctx, PublicKey toKey, Hash toPeer) {
        EncType type = toKey.getType();
        if (type != EncType.ELGAMAL_2048)
            throw new IllegalArgumentException();
        byte[] out = new byte[EncryptedBuildRecord.LENGTH];
        System.arraycopy(toPeer.getData(), 0, out, 0, PEER_SIZE);
        byte[] encrypted = ctx.elGamalEngine().encrypt(_data, toKey);
        // the elg engine formats it kind of weird, giving 257 bytes for each part rather than 256, so
        // we want to strip out that excess byte and store it in the record
        System.arraycopy(encrypted, 1, out, PEER_SIZE, 256);
        System.arraycopy(encrypted, 258, out, 256 + PEER_SIZE, 256);
        return new EncryptedBuildRecord(out);
    }

    /**
     * <p>Encrypts the record using ECIES.
     * Encrypt the record to the specified peer. ECIES only.
     * The ChaCha reply key and IV will be available via the getters
     * after this call.
     * For short records, derived keys will be available via
     * {@link #readLayerKey()}, readIVKey(), and readGarlicKeys() after this call.
     * See class javadocs for format.
     * See proposals 152 and 157.
     * @param ctx the router context
     * @param toKey the public key to encrypt to
     * @param toPeer the peer's identity hash
     * @return the encrypted build record, non-null
     * @throws IllegalArgumentException if key type is not ECIES
     * @throws IllegalStateException on encryption failure
     * @since 0.9.48
     */
    public EncryptedBuildRecord encryptECIESRecord(RouterContext ctx, PublicKey toKey, Hash toPeer) {
        EncType type = toKey.getType();
        if (type != EncType.ECIES_X25519)
            throw new IllegalArgumentException();
        boolean isShort = _data.length == LENGTH_EC_SHORT;
        byte[] out = new byte[isShort ? ShortEncryptedBuildRecord.LENGTH : EncryptedBuildRecord.LENGTH];
        System.arraycopy(toPeer.getData(), 0, out, 0, PEER_SIZE);
        HandshakeState state = null;
        try {
            KeyFactory kf = TEST ? TESTKF : ctx.commSystem().getXDHFactory();
            state = new HandshakeState(NoiseInit.PatternID.N, HandshakeState.INITIATOR, kf);
            state.getRemotePublicKey().setPublicKey(toKey.getData(), 0);
            state.start();
            state.writeMessage(out, PEER_SIZE, _data, 0, _data.length);
            EncryptedBuildRecord rv = isShort ? new ShortEncryptedBuildRecord(out) : new EncryptedBuildRecord(out);
            _chachaReplyAD = new byte[32];
            System.arraycopy(state.getHandshakeHash(), 0, _chachaReplyAD, 0, 32);
            byte[] ck = state.getChainingKey();
            if (isShort) {
                byte[] crk = new byte[32];
                byte[] newck = new byte[32];
                HKDF hkdf = new HKDF(ctx);
                hkdf.calculate(ck, ZEROLEN, INFO_1, newck, crk, 0);
                _chachaReplyKey = new SessionKey(crk);
                System.arraycopy(newck, 0, ck, 0, 32);
                byte[] dlk = new byte[32];
                hkdf.calculate(ck, ZEROLEN, INFO_2, newck, dlk, 0);
                _derivedLayerKey = new SessionKey(dlk);
                boolean isOBEP = readIsOutboundEndpoint();
                if (isOBEP) {
                    System.arraycopy(newck, 0, ck, 0, 32);
                    byte[] divk = new byte[32];
                    hkdf.calculate(ck, ZEROLEN, INFO_3, newck, divk, 0);
                    _derivedIVKey = new SessionKey(divk);
                    System.arraycopy(newck, 0, ck, 0, 32);
                    byte[] dgk = new byte[32];
                    hkdf.calculate(ck, ZEROLEN, INFO_4, newck, dgk, 0);
                    SessionKey sdgk = new SessionKey(dgk);
                    RatchetSessionTag rst = new RatchetSessionTag(newck);
                    _derivedGarlicKeys = new OneTimeSession(sdgk, rst);
                } else {
                    _derivedIVKey = new SessionKey(newck);
                }
            } else {
                _chachaReplyKey = new SessionKey(ck);
            }
            return rv;
        } catch (GeneralSecurityException gse) {
            throw new IllegalStateException("failed", gse);
        } finally {
            if (state != null)
                state.destroy();
        }
    }

    /**
     * <p>Returns the ChaCha reply key.
     * Valid after calling {@link #encryptECIESRecord} or after the decrypting constructor
     * with an ECIES private key.
     * See proposal 152.
     * @return the session key, or null if no ECIES encrypt/decrypt operation was performed
     * @since 0.9.48
     */
    public SessionKey getChaChaReplyKey() { return _chachaReplyKey; }

    /**
     * <p>Returns the ChaCha reply AD (Associated Data).
     * Valid after calling encryptECIESRecord() or after the decrypting constructor
     * with an ECIES private key.
     * See proposal 152.
     * @return the AD data (32 bytes), or null if no ECIES encrypt/decrypt operation was performed
     * @since 0.9.48
     */
    public byte[] getChaChaReplyAD() { return _chachaReplyAD; }

    /**
     * <p>Decrypts an encrypted build request record.
     * Decrypt the data from the specified record, writing the decrypted record into this instance's
     * data buffer
     * <p>
     * Caller MUST check that first 16 bytes of our hash matches first 16 bytes of encryptedRecord
     * before calling this. Not checked here.
     * <p>
     * The ChaCha reply key and IV will be available via the getters
     * after this call if ourKey is ECIES.
     * @param ctx the router context
     * @param ourKey our private key to decrypt with
     * @param encryptedRecord the encrypted build record
     * @throws DataFormatException on decrypt fail
     * @since 0.9.48
     */
    public BuildRequestRecord(RouterContext ctx, PrivateKey ourKey,
                              EncryptedBuildRecord encryptedRecord) throws DataFormatException {
        byte[] encrypted = encryptedRecord.getData();
        byte[] decrypted;
        EncType type = ourKey.getType();
        if (type == EncType.ELGAMAL_2048) {
            // A short build record is 218 bytes and the ElGamal layout below reads a
            // full 528-byte one, so a short record sent to an ElGamal build key would
            // throw IndexOutOfBoundsException out of the array copies, past the
            // DataFormatException this constructor is documented to throw. Refuse it
            // as the decrypt failure the caller already handles.
            if (encrypted.length < EncryptedBuildRecord.LENGTH)
                throw new DataFormatException("Short build record for an ElGamal build key");
            byte[] preDecrypt = new byte[514];
            System.arraycopy(encrypted, PEER_SIZE, preDecrypt, 1, 256);
            System.arraycopy(encrypted, PEER_SIZE + 256, preDecrypt, 258, 256);
            decrypted = ctx.elGamalEngine().decrypt(preDecrypt, ourKey);
            _isEC = false;
        } else if (type == EncType.ECIES_X25519) {
            // There's several reasons to get bogus-encrypted requests:
            // very old Java and i2pd routers that don't check the type at all and send ElG,
            // i2pd treating type 4 like type 1,
            // and very old i2pd routers like 0.9.32 that have all sorts of bugs.
            // The following 3 checks weed out about 85% before we get to the DH.

            // fast MSB check for key < 2^255
            if ((encrypted[PEER_SIZE + EC_LEN - 1] & 0x80) != 0)
                throw new DataFormatException("Bad public key, decryption failure");
            // i2pd 0.9.46/47 bug, treating us like type 1
            if (DataHelper.eq(ourKey.toPublic().getData(), 0, encrypted, PEER_SIZE, EC_LEN))
                throw new DataFormatException("Our own public key in the record, likely an i2pd 0.9.46/47 bug");
            // very old i2pd bug?
            if (DataHelper.eq(NULL_KEY, 0, encrypted, PEER_SIZE, EC_LEN))
                throw new DataFormatException("Null public key in the record, likely an ancient i2pd bug");
            HandshakeState state = null;
            try {
                KeyFactory kf = TEST ? TESTKF : ctx.commSystem().getXDHFactory();
                state = new HandshakeState(NoiseInit.PatternID.N, HandshakeState.RESPONDER, kf);
                state.getLocalKeyPair().setKeys(ourKey.getData(), 0,
                                                ourKey.toPublic().getData(), 0);
                state.start();
                int len = encryptedRecord.length();
                boolean isShort = len == ShortEncryptedBuildRecord.LENGTH;
                decrypted = new byte[isShort ? LENGTH_EC_SHORT : LENGTH_EC];
                state.readMessage(encrypted, PEER_SIZE, len - PEER_SIZE,
                                  decrypted, 0);
                _chachaReplyAD = new byte[32];
                System.arraycopy(state.getHandshakeHash(), 0, _chachaReplyAD, 0, 32);
                byte[] ck = state.getChainingKey();
                if (isShort) {
                    byte[] crk = new byte[32];
                    byte[] newck = new byte[32];
                    HKDF hkdf = new HKDF(ctx);
                    hkdf.calculate(ck, ZEROLEN, INFO_1, newck, crk, 0);
                    _chachaReplyKey = new SessionKey(crk);
                    System.arraycopy(newck, 0, ck, 0, 32);
                    byte[] dlk = new byte[32];
                    hkdf.calculate(ck, ZEROLEN, INFO_2, newck, dlk, 0);
                    _derivedLayerKey = new SessionKey(dlk);
                    boolean isOBEP = (decrypted[OFF_FLAG_EC_SHORT] & FLAG_OUTBOUND_ENDPOINT) != 0;
                    if (isOBEP) {
                        System.arraycopy(newck, 0, ck, 0, 32);
                        byte[] divk = new byte[32];
                        hkdf.calculate(ck, ZEROLEN, INFO_3, newck, divk, 0);
                        _derivedIVKey = new SessionKey(divk);
                        System.arraycopy(newck, 0, ck, 0, 32);
                        byte[] dgk = new byte[32];
                        hkdf.calculate(ck, ZEROLEN, INFO_4, newck, dgk, 0);
                        SessionKey sdgk = new SessionKey(dgk);
                        RatchetSessionTag rst = new RatchetSessionTag(newck);
                        _derivedGarlicKeys = new OneTimeSession(sdgk, rst);
                    } else {
                        _derivedIVKey = new SessionKey(newck);
                    }
                } else {
                    _chachaReplyKey = new SessionKey(ck);
                }
            } catch (GeneralSecurityException gse) {
                if (state != null) {
                    Log log = ctx.logManager().getLog(BuildRequestRecord.class);
                    if (log.shouldInfo())
                        log.info("ECIES BuildRecordRequest decryption failure:\n" + state);
                }
                throw new DataFormatException("ChaCha decryption failure", gse);
            } finally {
                if (state != null)
                    state.destroy();
            }
            _isEC = true;
        } else {
            throw new DataFormatException("Unsupported EncType " + type);
        }
        if (decrypted != null) {
            _data = decrypted;
        } else {
            throw new DataFormatException("Decryption failure");
        }
    }

    /**
     * <p>Creates a new ElGamal build request record.
     * Populate this instance with data.  A new buffer is created to contain the data, with the
     * necessary randomized padding.
     * <p>
     * ElGamal only. ECIES constructor below.
     *
     * @param ctx the application context
     * @param receiveTunnelId tunnel the current hop will receive messages on
     * @param peer current hop's identity, unused, no read() method
     * @param nextTunnelId id for the next hop, or where we send the reply (if we are the outbound endpoint)
     * @param nextHop next hop's identity, or where we send the reply (if we are the outbound endpoint)
     * @param nextMsgId message ID to use when sending on to the next hop (or for the reply)
     * @param layerKey tunnel layer key to be used by the peer
     * @param ivKey tunnel IV key to be used by the peer
     * @param replyKey key to be used when encrypting the reply to this build request
     * @param iv iv to be used when encrypting the reply to this build request
     * @param isInGateway are we the gateway of an inbound tunnel?
     * @param isOutEndpoint are we the endpoint of an outbound tunnel?
     * @since 0.9.18, was createRecord()
     */
    public BuildRequestRecord(I2PAppContext ctx, long receiveTunnelId, Hash peer, long nextTunnelId, Hash nextHop, long nextMsgId,
                             SessionKey layerKey, SessionKey ivKey, SessionKey replyKey, byte[] iv, boolean isInGateway,
                             boolean isOutEndpoint) {
        byte[] buf = new byte[LENGTH];
        _data = buf;
        _isEC = false;

       /* bytes     0-3: tunnel ID to receive messages as
        * bytes    4-35: local router identity hash
        * bytes   36-39: next tunnel ID
        * bytes   40-71: next router identity hash
        * bytes  72-103: AES-256 tunnel layer key
        * bytes 104-135: AES-256 tunnel IV key
        * bytes 136-167: AES-256 reply key
        * bytes 168-183: reply IV
        * byte      184: flags
        * bytes 185-188: request time (in hours since the epoch)
        * bytes 189-192: next message ID
        * bytes 193-221: uninterpreted / random padding
        */
        DataHelper.toLong(buf, OFF_RECV_TUNNEL, 4, receiveTunnelId);
        System.arraycopy(peer.getData(), 0, buf, OFF_OUR_IDENT, Hash.HASH_LENGTH);
        DataHelper.toLong(buf, OFF_SEND_TUNNEL, 4, nextTunnelId);
        System.arraycopy(nextHop.getData(), 0, buf, OFF_SEND_IDENT, Hash.HASH_LENGTH);
        System.arraycopy(layerKey.getData(), 0, buf, OFF_LAYER_KEY, SessionKey.KEYSIZE_BYTES);
        System.arraycopy(ivKey.getData(), 0, buf, OFF_IV_KEY, SessionKey.KEYSIZE_BYTES);
        System.arraycopy(replyKey.getData(), 0, buf, OFF_REPLY_KEY, SessionKey.KEYSIZE_BYTES);
        System.arraycopy(iv, 0, buf, OFF_REPLY_IV, IV_SIZE);
        if (isInGateway)
            buf[OFF_FLAG] |= FLAG_UNRESTRICTED_PREV;
        else if (isOutEndpoint)
            buf[OFF_FLAG] |= FLAG_OUTBOUND_ENDPOINT;
        long truncatedHour = ctx.clock().now();
        // prevent hop identification at top of the hour
        truncatedHour -= ctx.random().nextInt(90*1000);
        // this ignores leap seconds
        truncatedHour /= (60L*60L*1000L);
        DataHelper.toLong(buf, OFF_REQ_TIME, 4, truncatedHour);
        DataHelper.toLong(buf, OFF_SEND_MSG_ID, 4, nextMsgId);
        ctx.random().nextBytes(buf, OFF_SEND_MSG_ID+4, PADDING_SIZE);
    }

    /**
     * <p>Creates a new ECIES long build request record.
     * Populate this instance with data.  A new buffer is created to contain the data, with the
     * necessary randomized padding.
     * <p>
     * ECIES long record only. ElGamal constructor above.
     *
     * @param ctx the application context
     * @param receiveTunnelId tunnel the current hop will receive messages on
     * @param nextTunnelId id for the next hop, or where we send the reply (if we are the outbound endpoint)
     * @param nextHop next hop's identity, or where we send the reply (if we are the outbound endpoint)
     * @param nextMsgId message ID to use when sending on to the next hop (or for the reply)
     * @param layerKey tunnel layer key to be used by the peer
     * @param ivKey tunnel IV key to be used by the peer
     * @param replyKey key to be used when encrypting the reply to this build request
     * @param iv iv to be used when encrypting the reply to this build request
     * @param isInGateway are we the gateway of an inbound tunnel?
     * @param isOutEndpoint are we the endpoint of an outbound tunnel?
     * @param options 296 bytes max when serialized
     * @throws IllegalArgumentException if options too long
     * @since 0.9.48
     */
    public BuildRequestRecord(I2PAppContext ctx, long receiveTunnelId, long nextTunnelId, Hash nextHop, long nextMsgId,
                             SessionKey layerKey, SessionKey ivKey, SessionKey replyKey, byte[] iv, boolean isInGateway,
                             boolean isOutEndpoint, Properties options) {
        byte[] buf = new byte[LENGTH_EC];
        _data = buf;
        _isEC = true;

        DataHelper.toLong(buf, OFF_RECV_TUNNEL, 4, receiveTunnelId);
        DataHelper.toLong(buf, OFF_SEND_TUNNEL_EC, 4, nextTunnelId);
        System.arraycopy(nextHop.getData(), 0, buf, OFF_SEND_IDENT_EC, Hash.HASH_LENGTH);
        System.arraycopy(layerKey.getData(), 0, buf, OFF_LAYER_KEY_EC, SessionKey.KEYSIZE_BYTES);
        System.arraycopy(ivKey.getData(), 0, buf, OFF_IV_KEY_EC, SessionKey.KEYSIZE_BYTES);
        System.arraycopy(replyKey.getData(), 0, buf, OFF_REPLY_KEY_EC, SessionKey.KEYSIZE_BYTES);
        System.arraycopy(iv, 0, buf, OFF_REPLY_IV_EC, IV_SIZE);
        if (isInGateway)
            buf[OFF_FLAG_EC] |= FLAG_UNRESTRICTED_PREV;
        else if (isOutEndpoint)
            buf[OFF_FLAG_EC] |= FLAG_OUTBOUND_ENDPOINT;
        long truncatedMinute = ctx.clock().now();
        // prevent hop identification at top of the minute
        truncatedMinute -= ctx.random().nextInt(2048);
        // this ignores leap seconds
        truncatedMinute /= (60*1000L);
        DataHelper.toLong(buf, OFF_REQ_TIME_EC, 4, truncatedMinute);
        DataHelper.toLong(buf, OFF_EXPIRATION, 4, DEFAULT_EXPIRATION_SECONDS);
        DataHelper.toLong(buf, OFF_SEND_MSG_ID_EC, 4, nextMsgId);
        try {
            int off = DataHelper.toProperties(buf, OFF_OPTIONS, options);
            int sz = LENGTH_EC - off;
            if (sz > 0)
                ctx.random().nextBytes(buf, off, sz);
        } catch (Exception e) {
            throw new IllegalArgumentException("options", e);
        }
    }

    /**
     * <p>Creates a new ECIES short build request record.
     * Populate this instance with data.  A new buffer is created to contain the data, with the
     * necessary randomized padding.
     * <p>
     * ECIES short record only. ElGamal constructor above.
     *
     * @param ctx the application context
     * @param receiveTunnelId tunnel the current hop will receive messages on
     * @param nextTunnelId id for the next hop, or where we send the reply (if we are the outbound endpoint)
     * @param nextHop next hop's identity, or where we send the reply (if we are the outbound endpoint)
     * @param nextMsgId message ID to use when sending on to the next hop (or for the reply)
     * @param isInGateway are we the gateway of an inbound tunnel?
     * @param isOutEndpoint are we the endpoint of an outbound tunnel?
     * @param options 98 bytes max when serialized
     * @throws IllegalArgumentException if options too long
     * @since 0.9.51
     */
    public BuildRequestRecord(I2PAppContext ctx, long receiveTunnelId, long nextTunnelId, Hash nextHop, long nextMsgId,
                              boolean isInGateway, boolean isOutEndpoint, Properties options) {
        byte[] buf = new byte[LENGTH_EC_SHORT];
        _data = buf;
        _isEC = true;

        DataHelper.toLong(buf, OFF_RECV_TUNNEL, 4, receiveTunnelId);
        DataHelper.toLong(buf, OFF_SEND_TUNNEL_EC, 4, nextTunnelId);
        System.arraycopy(nextHop.getData(), 0, buf, OFF_SEND_IDENT_EC, Hash.HASH_LENGTH);
        if (isInGateway)
            buf[OFF_FLAG_EC_SHORT] |= FLAG_UNRESTRICTED_PREV;
        else if (isOutEndpoint)
            buf[OFF_FLAG_EC_SHORT] |= FLAG_OUTBOUND_ENDPOINT;
        // 2 bytes unused flags = 0
        // 1 byte layer enc. type = 0
        long truncatedMinute = ctx.clock().now();
        // prevent hop identification at top of the minute
        truncatedMinute -= ctx.random().nextInt(2048);
        // this ignores leap seconds
        truncatedMinute /= (60*1000L);
        DataHelper.toLong(buf, OFF_REQ_TIME_EC_SHORT, 4, truncatedMinute);
        DataHelper.toLong(buf, OFF_EXPIRATION_SHORT, 4, DEFAULT_EXPIRATION_SECONDS);
        DataHelper.toLong(buf, OFF_SEND_MSG_ID_EC_SHORT, 4, nextMsgId);
        try {
            int off = DataHelper.toProperties(buf, OFF_OPTIONS_SHORT, options);
            int sz = LENGTH_EC_SHORT - off;
            if (sz > 0)
                ctx.random().nextBytes(buf, off, sz);
        } catch (Exception e) {
            throw new IllegalArgumentException("options", e);
        }
    }

    /**
     * <p>Concise summary for log output: crypto type, hop role and tunnel IDs.
     * No key material; no expiration (callers log elapsed or age deltas
     * separately when relevant); no next-identity (callers print the peer hash
     * in the message header).
     * <p>
     * One continuation line, not two: the type, the role and the two tunnel ids
     * are one record's worth of values and fit inside the line limit together, so
     * a caller that already has a subject line spends two lines on this, not
     * three. Starts with a newline and an asterisk.
     *
     * @return a string representation
     * @since 0.9.24
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(64);
        buf.append("\n* ").append(_isEC ? "ECIES" : "ElGamal");
        if (_data.length == LENGTH_EC_SHORT)
            buf.append(" Short");
        buf.append(" record, ").append(role(readIsInboundGateway(),
                                            readIsOutboundEndpoint()));
        buf.append(" * Receive TunnelID: ").append(readReceiveTunnelId());
        if (!readIsOutboundEndpoint())
            buf.append(" * Next TunnelID: ").append(readNextTunnelId());
        return buf.toString();
    }

    /**
     * <p>The hop's role in the tunnel, in the plain words the logs use instead of
     * the IBGW / OBEP shorthands.
     *
     * @param inboundGateway true if this hop receives the tunnel from the client
     * @param outboundEndpoint true if this hop forwards it to the final peer
     * @return the role name, never null
     * @since 0.9.72+
     */
    static String role(boolean inboundGateway, boolean outboundEndpoint) {
        return inboundGateway ? "inbound gateway" :
               outboundEndpoint ? "outbound endpoint" : "middle hop";
    }

    /**
     * <p>Key material for DEBUG-level build interop debugging only.
     * Never log this at INFO or above.
     * Starts with a newline and an asterisk for multi-line log entries.
     *
     * @return the key material dump, never null
     * @since 0.9.71+
     */
    public String toKeyString() {
        StringBuilder buf = new StringBuilder(256);
        buf.append("\n* Layer Key: ").append(readLayerKey())
           .append("\n* IV Key: ").append(readIVKey());
        if (_data.length != LENGTH_EC_SHORT) {
            buf.append("\n* Reply Key: ").append(readReplyKey())
               .append("\n* Reply IV: ").append(Base64.encode(readReplyIV()));
        }
        if (_isEC && readOptions() != null && readOptions().size() > 0) {
            buf.append("\n* Options: ").append(readOptions());
            if (_chachaReplyKey != null) {
                buf.append("\n* ChaCha Reply Key: ").append(_chachaReplyKey)
                   .append("\n* ChaCha Reply IV: ").append(Base64.encode(_chachaReplyAD));
            }
            if (_derivedGarlicKeys != null) {
                buf.append("\n* Garlic Reply Key: ").append(_derivedGarlicKeys.key)
                   .append("\n* Garlic Reply Tag: ").append(_derivedGarlicKeys.rtag);
            }
        }
        return buf.toString();
    }

}

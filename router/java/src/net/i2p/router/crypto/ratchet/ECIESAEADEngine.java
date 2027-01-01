package net.i2p.router.crypto.ratchet;

import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.HashMap;

import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.crypto.AEADBadTagException;

import com.southernstorm.noise.crypto.x25519.Curve25519;
import com.southernstorm.noise.protocol.ChaChaPolyCipherState;
import com.southernstorm.noise.protocol.CipherState;
import com.southernstorm.noise.protocol.CipherStatePair;
import com.southernstorm.noise.protocol.DHState;
import com.southernstorm.noise.protocol.HandshakeState;
import com.southernstorm.noise.protocol.NoiseInit;

import net.i2p.crypto.EncType;
import net.i2p.crypto.HKDF;
import net.i2p.crypto.KeyFactory;

import net.i2p.data.Base64;
import net.i2p.data.Certificate;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;

import net.i2p.data.LeaseSet2;
import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;
import net.i2p.data.SessionKey;

import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.GarlicClove;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.router.crypto.pqc.MLKEM;
import net.i2p.router.crypto.pqc.MLKEMKeyFactory;
import static net.i2p.router.crypto.ratchet.RatchetPayload.*;
import net.i2p.router.LeaseSetKeys;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.message.CloveSet;
import net.i2p.stat.StatManager;
import net.i2p.util.Log;

/**
 * <p>
 * ECIES+AEAD encryption engine providing New Session, New Session Reply, and Existing Session message handling
 * <p>
 * Four message shapes, and every scenario below is one of them. A new session
 * pays for the handshake with two keys and a MAC; every message after it names
 * the session with an eight-byte tag, and the payload carries its own MAC in
 * every shape. The scenario methods refer to these names.
 * <table class="doc-table">
 * <caption>The four ratchet message shapes</caption>
 * <thead><tr><th>Shape</th><th>Fields, in order</th><th>Minimum size</th></tr></thead>
 * <tbody>
 * <tr><td>New session (NS)</td><td>32 byte Elligator2 key, 32 byte static key and 16 byte MAC
 * as the ECIES-encrypted handshake block, then the payload and a 16 byte MAC</td><td>103 bytes</td></tr>
 * <tr><td>New session, anonymous (NS-N)</td><td>32 byte ephemeral key, not Elligator2, then the
 * payload and a 16 byte MAC</td><td>55 bytes</td></tr>
 * <tr><td>New session reply (NSR)</td><td>8 byte session tag, 32 byte Elligator2 key and 16 byte
 * MAC as the handshake block, then the payload and a 16 byte MAC</td><td>72 bytes</td></tr>
 * <tr><td>Existing session (ES)</td><td>8 byte session tag, then the payload and a 16 byte MAC</td><td>24 bytes</td></tr>
 * </tbody>
 * </table>
 * <p>
 * A new-session payload starts with a 7 byte datetime block, which is why its
 * minimum is larger; an existing-session payload has none.
 * <p>
 * No, this does not extend ElGamalAESEngine or AEADEngine or CryptixAEADEngine.
 *
 * @since 0.9.44
 */
public final class ECIESAEADEngine {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for ratchet decryption. */
    private final Log _log;
    /** <p>Engine for the legacy muxed encryption types. */
    private final MuxedEngine _muxedEngine;
    /** <p>Engine for the post-quantum muxed types. */
    private final MuxedPQEngine _muxedPQEngine;
    /** <p>Key derivation function for the ratchet. */
    private final HKDF _hkdf;
    /** <p>Key factory for the X25519 ratchet. */
    private final Elg2KeyFactory _edhThread;
    /** <p>Key factory for ML-KEM 768, started on demand. */
    private MLKEMKeyFactory _mlkem768Thread;
    /** <p>True while the engine is running. */
    private volatile boolean _isRunning;
    /** <p>True once shutdown() has run, so a late caller cannot restart the
     * key factories or start a new one. */
    private volatile boolean _isShutdown;

    /** <p>Shared empty array for zero-length values. */
    private static final byte[] ZEROLEN = new byte[0];
    /** <p>Length of a short ratchet tag, in bytes. */
    private static final int TAGLEN = 8;
    /** <p>Length of a truncated MAC, in bytes. */
    private static final int MACLEN = 16;
    /** <p>Length of an X25519 key, in bytes. */
    private static final int KEYLEN = 32;
    /** <p>Length of a block header, in bytes. */
    private static final int BHLEN = RatchetPayload.BLOCK_HEADER_SIZE;  // 3
    /** <p>Size of a datetime block, in bytes. */
    private static final int DATETIME_SIZE = BHLEN + 4; // 7
    /** <p>Overhead of a NS-encrypted payload, in bytes. */
    private static final int NS_OVERHEAD = KEYLEN + KEYLEN + MACLEN + MACLEN; // 96
    /** <p>Overhead of an NS-N encrypted payload, in bytes. */
    private static final int NS_N_OVERHEAD = KEYLEN + MACLEN; // 48
    /** <p>Overhead of an NSR-encrypted payload, in bytes. */
    private static final int NSR_OVERHEAD = TAGLEN + KEYLEN + MACLEN + MACLEN; // 72
    /** <p>Overhead of an ES-encrypted payload, in bytes. */
    private static final int ES_OVERHEAD = TAGLEN + MACLEN; // 24
    /** <p>Minimum new-session message size in bytes (103). */
    static final int MIN_NS_SIZE = NS_OVERHEAD + DATETIME_SIZE; // 103
    /** <p>Smallest valid NS-N encrypted payload, in bytes. */
    private static final int MIN_NS_N_SIZE = NS_N_OVERHEAD + DATETIME_SIZE; // 55
    /** <p>Smallest valid NSR-encrypted payload, in bytes. */
    private static final int MIN_NSR_SIZE = NSR_OVERHEAD; // 72
    /** <p>Smallest valid ES-encrypted payload, in bytes. */
    private static final int MIN_ES_SIZE = ES_OVERHEAD; // 24
    /** <p>Smallest payload any encryption type accepts. */
    private static final int MIN_ENCRYPTED_SIZE = MIN_ES_SIZE;
    /** <p>All-zero public key for comparisons. */
    private static final byte[] NULLPK = new byte[KEYLEN];
    /** <p>Maximum padding added to an encrypted payload. */
    private static final int MAXPAD = 16;
    /** <p>Next-key blocks one ratchet frame may carry - one forward, one reverse. */
    static final int MAX_NEXT_KEYS = 2;
    /** <p>Maximum age of a New Session request in ms. */
    static final long MAX_NS_AGE = 5*60*1000L;
    /** <p>An NS datetime may be up to 2 minutes in the future. */
    private static final long MAX_NS_FUTURE = 2*60*1000L;
    /** <p>Debug flag to send an ACKREQ in every ES. */
    private static final boolean ACKREQ_IN_ES = false;
    /** <p>Empty clove array for failed ElGamal decryptions. */
    private static final GarlicClove[] NO_GARLIC = new GarlicClove[] {};
    /** <p>Empty clove set returned on failure. */
    private static final CloveSet NO_CLOVES = new CloveSet(NO_GARLIC, Certificate.NULL_CERT, 0, 0);

    /** <p>HKDF info string for the attach payload key. */
    private static final String INFO_6 = "AttachPayloadKDF";

    /** <p>Rate stat period for the decryption statistics. */
    private static final long[] RATES = new long[] { 60*1000L };

    /**
     * <p>Frequency stat for a decryption that established a new session.
     * <p>A constant, like the two below it, so the write sites and the
     * registrations in this class cannot drift apart. The pair of success counters
     * was dropped once, leaving only the failure count, which cannot say whether a
     * flood of failed new sessions is junk on the wire or real session churn -
     * 242,385 failed PQ new-session decrypts in 6h22m with nothing beside them.
     *
     * @since 0.9.72+
     */
    private static final String STAT_DECRYPT_NEW_SESSION = "crypto.eciesAEAD.decryptNewSession";
    /**
     * <p>Frequency stat for a message that matched a tag we already hold and
     * decrypted - an Existing Session message, or a New Session Reply on a
     * handshake still in flight. Both arms of {@link #xx_decryptFast} write it, as
     * they do upstream: the name is the historical one, and the count is the
     * denominator the failure ratio needs.
     *
     * @since 0.9.72+
     */
    private static final String STAT_DECRYPT_EXISTING = "crypto.eciesAEAD.decryptExistingSession";
    /**
     * <p>Frequency stat for a failure to decrypt a new-session message with a
     * post-quantum key.
     * <p>Package-visible, like the size constants below it, because
     * {@link MuxedPQEngine} writes it. The hybrid engine's PQ attempt is the one a
     * peer that has not adopted the PQ key types still drives, and the count is
     * what says so - 242,385 of them in 6h22m on one router, against a total
     * decrypt-failure count that cannot be split.
     *
     * @since 0.9.72+
     */
    static final String STAT_PQ_DECRYPT_FAILED = "crypto.eciesAEAD.pqDecryptFailed";
    /**
     * <p>Frequency stat for a message that reached the post-quantum new-session
     * stage but is below the minimum size for the PQ type, so no PQ decrypt was
     * attempted at all.
     * <p>Package-visible, written by {@link MuxedPQEngine}. Every EC-sized message
     * to a muxed PQ destination passes through that stage, and until now the
     * skipped ones were counted with the genuine failures - 1,119 of them beside
     * 312,550 real no-tag failures in one 8.5-hour window, against a PQ total that
     * cannot be split.
     *
     * @since 0.9.72+
     */
    static final String STAT_PQ_NS_TOO_SMALL = "crypto.eciesAEAD.pqNewSessionTooSmall";
    /**
     * <p>Frequency stat for a post-quantum garlic message that arrived with no session
     * tags to try at all, for either half of a muxed destination.
     * <p>Public because {@link net.i2p.router.message.GarlicMessageParser} writes it, in
     * another package. That parser is where a PQ message ends when no engine produced
     * cloves, and its count is far above the new-session counters above: 385,982 failures in
     * 159 minutes on a live router, against 1,092 in {@link #STAT_PQ_DECRYPT_FAILED} over the
     * same boot. The parser's own row is throttled a thousand to one, so nothing in the log
     * or on the stats page showed the size of it.
     *
     * @since 0.9.72+
     */
    public static final String STAT_PQ_GARLIC_NO_TAGS = "crypto.eciesAEAD.pqGarlicNoTags";

    /**
     * <p>Frequency stat for a post-quantum garlic message whose tag matched no session even
     * though tags were in hand - a key or tag mismatch, not a missing session.
     * <p>Written by {@link net.i2p.router.message.GarlicMessageParser}. Split from
     * {@link #STAT_PQ_GARLIC_NO_TAGS} because the two need different answers: one is a
     * destination we have no session with, the other is a session that has fallen out of
     * step.
     *
     * @since 0.9.72+
     */
    public static final String STAT_PQ_GARLIC_NO_MATCH = "crypto.eciesAEAD.pqGarlicNoMatch";

    /**
     * <p>Frequency stat for a decryption that matched no tag and no new session.
     *
     * @since 0.9.72+
     */
    private static final String STAT_DECRYPT_FAILED = "crypto.eciesAEAD.decryptFailed";

    /** <p>Next session overhead for the ML-KEM types: 112 bytes. */
    private static final int NS_MLKEM_OVERHEAD = NS_OVERHEAD + MACLEN;
    /** <p>Minimum ML-KEM-512 new-session message size, 800 + 112 + 7 = 919 bytes. */
    static final int MIN_NS_MLKEM512_SIZE =
        EncType.MLKEM512_X25519_INT.getPubkeyLen() + NS_MLKEM_OVERHEAD + DATETIME_SIZE;
    /** <p>Minimum ML-KEM-768 new-session message size, 1184 + 112 + 7 = 1303 bytes. */
    static final int MIN_NS_MLKEM768_SIZE =
        EncType.MLKEM768_X25519_INT.getPubkeyLen() + NS_MLKEM_OVERHEAD + DATETIME_SIZE;
    /** <p>Minimum ML-KEM-1024 new-session message size, 1568 + 112 + 7 = 1687 bytes. */
    static final int MIN_NS_MLKEM1024_SIZE =
        EncType.MLKEM1024_X25519_INT.getPubkeyLen() + NS_MLKEM_OVERHEAD + DATETIME_SIZE;
    /** <p>Smallest next session request with ML-KEM-512: 856 bytes. */
    private static final int MIN_NSR_MLKEM512_SIZE = EncType.MLKEM512_X25519_CT.getPubkeyLen() + MIN_NSR_SIZE + MACLEN;
    /** <p>Smallest next session request with ML-KEM-768: 1176 bytes. */
    private static final int MIN_NSR_MLKEM768_SIZE = EncType.MLKEM768_X25519_CT.getPubkeyLen() + MIN_NSR_SIZE + MACLEN;
    /** <p>Smallest next session request with ML-KEM-1024: 1656 bytes. */
    private static final int MIN_NSR_MLKEM1024_SIZE = EncType.MLKEM1024_X25519_CT.getPubkeyLen() + MIN_NSR_SIZE + MACLEN;
    /**
     * <p>Caller MUST call {@link #startup()} to get threaded generation.
     * Will still work without, will just generate inline.
     * <p>
     * startup() is called from {@link RatchetSKM} constructor so it's deferred until we need it.
     * @param ctx the router context used to obtain the log, stats and sub-engines
     */
    public ECIESAEADEngine(RouterContext ctx) {
        _context = ctx;
        _log = _context.logManager().getLog(ECIESAEADEngine.class);
        _muxedEngine = new MuxedEngine(ctx);
        _muxedPQEngine = new MuxedPQEngine(ctx);
        _hkdf = new HKDF(ctx);
        _edhThread = new Elg2KeyFactory(ctx);

        createDecryptStats(_context.statManager());
    }

    /**
     * <p>Register the four decrypt counters this engine family writes.
     * <p>Required, not {@code createFrequencyStat()}: that form is a no-op in the
     * router unless {@code stat.full} is set, and {@code updateFrequency()} drops
     * the update for a name nobody created. The pair of success counters was
     * dropped from the constructor once already and nothing failed - only the
     * failure count survived, and a failure count alone cannot tell junk on the
     * wire from real session churn. Extracted, with the names as constants, so a
     * test can pin all three registrations.
     *
     * @param stats the context's stat manager, never null
     * @since 0.9.72+
     */
    static void createDecryptStats(StatManager stats) {
        stats.createRequiredFrequencyStat(STAT_DECRYPT_NEW_SESSION,
                "ECIES/AEAD new-session decrypts", "Encryption", RATES);
        stats.createRequiredFrequencyStat(STAT_DECRYPT_EXISTING,
                "ECIES/AEAD existing-session decrypts", "Encryption", RATES);
        stats.createRequiredFrequencyStat(STAT_DECRYPT_FAILED,
                "ECIES/AEAD decrypt failures", "Encryption", RATES);
        stats.createRequiredFrequencyStat(STAT_PQ_DECRYPT_FAILED,
                "PQ new-session decrypt failures", "Encryption", RATES);
        stats.createRequiredFrequencyStat(STAT_PQ_NS_TOO_SMALL,
                "PQ new-session attempts skipped as too small", "Encryption", RATES);
        stats.createRequiredFrequencyStat(STAT_PQ_GARLIC_NO_TAGS,
                "PQ garlic messages with no tags to try", "Encryption", RATES);
        stats.createRequiredFrequencyStat(STAT_PQ_GARLIC_NO_MATCH,
                "PQ garlic messages with no matching tag", "Encryption", RATES);
    }

    /**
     * <p>May be called multiple times.
     */
    public synchronized void startup() {
        if (!_isRunning && !_isShutdown) {
            _edhThread.start();
            _isRunning = true;
        }
    }

    /**
     * <p>Cannot be restarted.
     */
    public synchronized void shutdown() {
        _isShutdown = true;
        _isRunning = false;
        _edhThread.shutdown();
        synchronized(this) {
            if (_mlkem768Thread != null)
                _mlkem768Thread.shutdown();
        }
    }

    /**
     * <p>True between startup() and shutdown(), i.e. while the ElGamal precalc
     * thread is meant to be running. A startup() after shutdown() leaves this
     * false, since the engine cannot be restarted.
     *
     * @return true if the engine's key factories are running
     * @since 0.9.72+
     */
    public synchronized boolean isRunning() {
        return _isRunning;
    }


    /**
     * <p>Try to decrypt the message with one or both of the given private keys.
     *
     * @param data the encrypted CloveSet to decrypt
     * @param elgKey must be ElG, non-null
     * @param ecKey must be EC, non-null
     * @param keyManager holds the session key material and ratchet preference
     * @return decrypted data or null on failure
     * @throws DataFormatException if the underlying garlic parse fails and cannot be
     * recovered by trying the remaining crypto schemes
     */
    public CloveSet decrypt(byte[] data, PrivateKey elgKey, PrivateKey ecKey, MuxedSKM keyManager) throws DataFormatException {
        return _muxedEngine.decrypt(data, elgKey, ecKey, keyManager);
    }

    /**
     * <p>Try to decrypt the message with one or both of the given private keys.
     *
     * @param data the encrypted CloveSet to decrypt
     * @param ecKey must be EC, non-null
     * @param pqKey must be PQ, non-null
     * @param keyManager holds the session key material and ratchet preference
     * @return decrypted data or null on failure
     * @throws DataFormatException if the data is malformed
     * @since 0.9.67
     */
    public CloveSet decrypt(byte[] data, PrivateKey ecKey, PrivateKey pqKey, MuxedPQSKM keyManager) throws DataFormatException {
        return _muxedPQEngine.decrypt(data, ecKey, pqKey, keyManager);
    }

    /**
     * <p>Decrypt the message using the given private key
     * and using tags from the specified key manager.
     * This works according to the
     * ECIES+AEAD algorithm in the data structure spec.
     * <p>
     * Warning - use the correct SessionKeyManager. Clients should instantiate their own.
     * Clients using {@link net.i2p.I2PAppContext#sessionKeyManager} may be correlated with the router,
     * unless you are careful to use different keys.
     *
     * @param data the encrypted CloveSet to decrypt
     * @param targetPrivateKey private key matching the encryption type of the data
     * @param keyManager holds the session tags and key material used to decrypt
     * @return decrypted data or null on failure
     * @throws DataFormatException if the underlying garlic parse fails and cannot be
     * recovered by trying the remaining crypto schemes
     */
    public CloveSet decrypt(byte[] data, PrivateKey targetPrivateKey,
                            RatchetSKM keyManager) throws DataFormatException {
        try {
            return x_decrypt(data, targetPrivateKey, keyManager);
        } catch (DataFormatException dfe) {
            // One short line at WARN. The stack is debug-only: this is a remote
            // peer's payload, so the frames are our own receive path, and a peer
            // can trigger it per packet - one malformed NewSession was 100 log
            // lines, stack and hex dump of the frame included.
            if (_log.shouldDebug())
                _log.debug("ECIES decryption failed -> " + DataHelper.messageOf(dfe), dfe);
            else if (_log.shouldWarn())
                _log.warn("ECIES decryption failed -> " + DataHelper.messageOf(dfe));
            return NO_CLOVES;
        } catch (Exception e) {
            // Plain line at WARN; the stack is debug-only, so an unexpected
            // fault repeating per message cannot fill the log with frames.
            if (_log.shouldDebug())
                _log.debug("ECIES decryption failed -> " + DataHelper.messageOf(e), e);
            else if (_log.shouldWarn())
                _log.warn("ECIES decryption failed -> " + DataHelper.messageOf(e));
            return NO_CLOVES;
        }
    }

    /**
     * <p>Decrypts a received message into cloves.
     *
     * @param data the message bytes
     * @param targetPrivateKey the key to decrypt with
     * @param keyManager the manager of the session keys
     * @return the decrypted clove set
     * @throws DataFormatException if the message is invalid
     */
    private CloveSet x_decrypt(byte[] data, PrivateKey targetPrivateKey,
                               RatchetSKM keyManager) throws DataFormatException {
        checkType(targetPrivateKey.getType());
        if (data == null) {
            if (_log.shouldError()) _log.error("Decrypting a clove set -> No data to decrypt");
            return null;
        }
        if (data.length < MIN_ENCRYPTED_SIZE) {
            if (_log.shouldWarn())
                _log.warn("Data is less than the minimum size (" + data.length + " < " + MIN_ENCRYPTED_SIZE + ")");
            return null;
        }

        byte[] tag = new byte[TAGLEN];
        System.arraycopy(data, 0, tag, 0, TAGLEN);
        RatchetSessionTag st = new RatchetSessionTag(tag);
        SessionKeyAndNonce key = keyManager.consumeTag(st);
        CloveSet decrypted;
        if (key != null) {
            decrypted = xx_decryptFast(tag, st, key, data, targetPrivateKey, keyManager);
            // we do NOT retry as NS
        } else {
            decrypted = x_decryptSlow(data, targetPrivateKey, keyManager);
        }
        if (decrypted == null && _log.shouldDebug())
            _log.debug("Decrypting a ratchet message failed -> Neither the tag nor a new session matched" +
                       " * Tag: " + st.fingerprint());
        return decrypted;
    }

    /**
     * <p>NSR/ES only. For MuxedEngine use only.
     *
     * @param data the encrypted CloveSet to decrypt
     * @param targetPrivateKey private key matching the encryption type of the data
     * @param keyManager holds the session tags and key material used to decrypt
     * @return the decrypted cloves, null if no key was found for the tag, or an
     *         empty set if the decrypt or the payload parse failed
     * @throws DataFormatException if the payload cannot be parsed as a garlic clove set
     * @since 0.9.46
     */
    CloveSet decryptFast(byte[] data, PrivateKey targetPrivateKey,
                         RatchetSKM keyManager) throws DataFormatException {
        try {
            return x_decryptFast(data, targetPrivateKey, keyManager);
        } catch (DataFormatException dfe) {
            if (_log.shouldWarn())
                _log.warn("ECIES decryption failed -> " + DataHelper.messageOf(dfe));
            return NO_CLOVES;
        } catch (Exception e) {
            // Plain line at WARN; the stack is debug-only, so an unexpected
            // fault repeating per message cannot fill the log with frames.
            if (_log.shouldDebug())
                _log.debug("ECIES decryption failed -> " + DataHelper.messageOf(e), e);
            else if (_log.shouldWarn())
                _log.warn("ECIES decryption failed -> " + DataHelper.messageOf(e));
            return NO_CLOVES;
        }
    }

    /**
     * <p>NSR/ES only.
     *
     * @param data the encrypted NewSessionReply or ExistingSession message
     * @param targetPrivateKey our private key matching the message's encryption type
     * @param keyManager the key manager whose session tags are searched for the tag
     * @return the decrypted cloves, or null if the 8-byte tag is unknown or the
     *         data is below the minimum size
     * @throws DataFormatException if the payload cannot be parsed as a garlic clove set
     * @since 0.9.46
     */
    private CloveSet x_decryptFast(byte[] data, PrivateKey targetPrivateKey,
                                   RatchetSKM keyManager) throws DataFormatException {
        if (data.length < MIN_ENCRYPTED_SIZE) {
            if (_log.shouldDebug())
                _log.debug("Data is less than the minimum size (" + data.length + " < " + MIN_ENCRYPTED_SIZE + ")");
            return null;
        }
        byte[] tag = new byte[TAGLEN];
        System.arraycopy(data, 0, tag, 0, TAGLEN);
        RatchetSessionTag st = new RatchetSessionTag(tag);
        SessionKeyAndNonce key = keyManager.consumeTag(st);
        CloveSet decrypted;
        if (key != null) {
            decrypted = xx_decryptFast(tag, st, key, data, targetPrivateKey, keyManager);
        } else {
            decrypted = null;
        }
        return decrypted;
    }

    /**
     * <p>NSR/ES only.
     *
     * @param tag the 8-byte session tag copied out of the start of data
     * @param st the session tag object built from those 8 bytes
     * @param key non-null key and nonce the key manager holds for that tag
     * @param data the encrypted NewSessionReply or ExistingSession message
     * @param targetPrivateKey our private key matching the message's encryption type
     * @param keyManager holds the session tags and key material used to decrypt
     * @return the decrypted cloves, or null if the reply is too short or the MAC
     *         check fails
     * @throws DataFormatException if the payload cannot be parsed as a garlic clove set
     * @since 0.9.46
     */
    private CloveSet xx_decryptFast(byte[] tag, RatchetSessionTag st, SessionKeyAndNonce key,
                                    byte[] data, PrivateKey targetPrivateKey,
                                    RatchetSKM keyManager) throws DataFormatException {
        CloveSet decrypted;
        final boolean shouldDebug = _log.shouldDebug();
        HandshakeState state = key.getHandshakeState();
        if (state == null) {
            if (shouldDebug) {
                _log.debug("Decrypting an Existing Session message -> Tag: " + st.fingerprint() +
                           " * Nonce: " + key.getNonce() + " * Size: " + data.length + " bytes");
            }
            decrypted = decryptExistingSession(tag, data, key, targetPrivateKey, keyManager);
        } else {
            // it's important not to attempt decryption for too-short packets,
            // because Noise will destroy() the handshake state on failure,
            // and we don't clone() on the first one, so it's fatal.
            EncType type = targetPrivateKey.getType();
            int min = getMinNSRSize(type);
            if (data.length >= min) {
                if (shouldDebug) {
                    _log.debug("Decrypting a NewSessionReply -> Tag: " + st.fingerprint() +
                               " * Nonce: " + key.getNonce() + " * Size: " + data.length + " bytes");
                }
                decrypted = decryptNewSessionReply(tag, st, data, key, state, keyManager);
            } else {
                decrypted = null;
                if (_log.shouldWarn()) {
                    String suffix = decryptWarnSuffix("Below the minimum for the type", key);
                    if (suffix != null) {
                        _log.warn(Log.placeTally(nsrTooSmallLine(st, key, data.length, min), suffix));
                    }
                }
            }
        }
        // Both arms, not the reply arm alone. This block once sat inside the
        // else, so an ExistingSession decrypt - the overwhelmingly common case,
        // every message of every established session - incremented neither
        // counter, and the stats page read 3 existing-session decrypts a minute
        // against 380 new-session ones. The counter is named for what it now
        // counts.
        if (decrypted == null) {
            _context.statManager().updateFrequency(STAT_DECRYPT_FAILED);
        } else {
            _context.statManager().updateFrequency(STAT_DECRYPT_EXISTING);
        }
        return decrypted;
    }

    /**
     * <p>Name the peer a decryption was for - a NewSessionReply or an existing-session
     * message. An undecrypted message proves nothing about its sender, so this is the static
     * key of the session we started or the one the key manager holds for the tag, the only
     * identity available before the payload opens. It is not a router hash, so it is
     * deliberately not bracketed.
     *
     * @param key the key and nonce the tag was consumed with
     * @return 8 characters of the peer's Base 64 static key, or unknown
     */
    static String peerKeyOf(SessionKeyAndNonce key) {
        PublicKey remote = key.getRemoteKey();
        return remote != null ? remote.fingerprint() : "unknown";
    }

    /**
     * <p>The reason a NewSessionReply is refused when the handshake state its tag
     * names has already been torn down. Distinct from "State clone failed": that one
     * is the copy failing, this one is the original being gone - the chain cannot be
     * continued and a new handshake is the only way forward.
     *
     * @since 0.9.72+
     */
    static final String NSR_STATE_DESTROYED = "State already destroyed";

    /**
     * <p>The one line for a NewSessionReply that will not decrypt, so a failed
     * handshake is a single event: the reason, then the tag we issued and the peer
     * we asked. The caller used to add a second line claiming a MAC failure for
     * every null return, including the ones whose reason was something else.
     *
     * @param reason what failed, capitalized, after the arrow
     * @param st the session tag from the message
     * @param key the key and nonce the tag was consumed with
     * @return the line, on the house segments
     */
    static String nsrFailureLine(String reason, RatchetSessionTag st, SessionKeyAndNonce key) {
        return "NewSessionReply did not decrypt -> " + reason +
               " * Tag: " + st.fingerprint() + " * Peer key: " + peerKeyOf(key);
    }

    /**
     * <p>The throttled WARN form of the line above: the same row with the collapsed-repeat
     * tally placed on the line it fits on.
     * <p>The row is 94 characters with a tag and a peer key, so a 14-character tally
     * appended to it lands at 108 - over the column, and 227 of these rows in 9h52m read
     * that way. The tally goes through {@link Log#placeTally}, which re-wraps the row at
     * its last segment boundary instead of running it over.
     *
     * @param reason what failed, capitalized, after the arrow
     * @param st the session tag from the message
     * @param key the key and nonce the tag was consumed with
     * @param tally the collapsed-repeat tally, from {@link Log#suppressedTally}, empty for
     *              none
     * @return the row, every emitted line inside the column
     * @since 0.9.72+
     */
    static String nsrWarnLine(String reason, RatchetSessionTag st, SessionKeyAndNonce key,
                              String tally) {
        return Log.placeTally(nsrFailureLine(reason, st, key), tally);
    }

    /**
     * <p>The line for a NewSessionReply too short to attempt - a different finding
     * from one that failed to decrypt, and the handshake state is still there to
     * be used, which the old wording got backwards by blaming a state that was gone.
     *
     * @param st the session tag from the message
     * @param key the key and nonce the tag was consumed with
     * @param size the message size, in bytes
     * @param min the minimum size for this encryption type, in bytes
     * @return the line, wrapped onto the house segments
     */
    static String nsrTooSmallLine(RatchetSessionTag st, SessionKeyAndNonce key, int size, int min) {
        return "NewSessionReply too short to decrypt -> Below the minimum for the type" +
               "\n* Tag: " + st.fingerprint() + " * Peer key: " + peerKeyOf(key) +
               "\n* Data size: " + size + " bytes * Minimum: " + min + " bytes";
    }

    /**
     * <p>Minimum gap between decryption failure warnings for one peer and one reason -
     * a handshake reply that will not decrypt or an existing-session message whose MAC
     * does not verify.
     * <p>
     * A peer that cannot finish a handshake answers every attempt with a reply
     * that will not decrypt, and every attempt carries its own session tag, so
     * each failure is a separate event and one row per failure is one row per
     * attempt. Measured on a live router: 22,477 such rows in a 15 h ring, every
     * one with a distinct tag, and a single peer wrote 568 of them in one minute
     * - a third of everything the ring held that minute, for a finding that
     * changes nothing about what the router does next. The first failure of a
     * kind is written in full and the rest are counted onto the next one.
     * <p>An existing session fails the same way in bursts: 24 MAC failures arrived in
     * under a second, 48 rows, every pair identical and none of them naming a peer.
     *
     * @since 0.9.72+
     */
    static final long DECRYPT_WARN_INTERVAL_MS = 60 * 1000L;

    /**
     * <p>How long a peer's failure record is kept after its last row. A peer that
     * stops failing stops holding a record, so the map tracks current offenders
     * rather than every peer ever handshake-failed with.
     */
    static final long DECRYPT_WARN_TTL_MS = 10 * 60 * 1000L;

    /** <p>Records held before the stale ones are pruned. @since 0.9.72+ */
    static final int DECRYPT_WARN_MAX_RECORDS = 64;

    /**
     * <p>Peer-and-reason key to {when the row was last written, rows counted since
     * then}. Its own monitor, not the engine's: the failure rate is tens a
     * minute, so the lock costs nothing and it keeps the read-modify-write of the
     * counter atomic, which an unguarded map would race on.
     */
    private static final Map<String, long[]> _decryptWarns = new HashMap<>(16);

    /**
     * <p>Whether a decryption failure of this reason for this peer is written now, and
     * what has been counted away since the last time it was. Shared by the handshake
     * rows and the existing-session rows: both are one peer failing the same way over and
     * over, and one limiter per message type would let each family write its own burst.
     *
     * @param peerKey the peer's static-key fingerprint, as the row prints it,
     *                never null
     * @param reason the failure, as it appears after the arrow, never null
     * @param now current time in ms
     * @return the text to append to the row - empty, or {@code " (1/N shown)"}
     *         for the N failures counted since the last row - or null when this
     *         failure is only counted and no row is written
     * @since 0.9.72+
     */
    static String decryptWarnSuffix(String peerKey, String reason, long now) {
        String key = peerKey + ' ' + reason;
        synchronized (_decryptWarns) {
            long[] rec = _decryptWarns.get(key);
            if (rec == null) {
                pruneDecryptWarns(now);
                _decryptWarns.put(key, new long[] {now, 0});
                return "";
            }
            if (now - rec[0] < DECRYPT_WARN_INTERVAL_MS) {
                rec[1]++;
                return null;
            }
            long suppressed = rec[1];
            rec[0] = now;
            rec[1] = 0;
            return Log.suppressedTally(suppressed);
        }
    }

    /**
     * <p>Drops records that have not written a row for {@link #DECRYPT_WARN_TTL_MS}, and
     * clears the rest if the map is still over the cap, so a router that
     * handshakes with thousands of peers cannot grow it without bound. Call with
     * the map's monitor held.
     *
     * @param now current time in ms
     */
    private static void pruneDecryptWarns(long now) {
        if (_decryptWarns.size() < DECRYPT_WARN_MAX_RECORDS) {return;}
        _decryptWarns.values().removeIf(rec -> now - rec[0] > DECRYPT_WARN_TTL_MS);
        if (_decryptWarns.size() >= DECRYPT_WARN_MAX_RECORDS) {_decryptWarns.clear();}
    }

    /**
     * <p>How many peer failure records the limiter is holding.
     *
     * @return the number of records, for the tests that pin the cap and the pruning
     * @since 0.9.72+
     */
    static int decryptWarnRecordCount() {
        synchronized (_decryptWarns) {return _decryptWarns.size();}
    }

    /**
     * <p>The suppression suffix for one NewSessionReply failure row, keyed on the
     * peer the reply came from and the reason it failed.
     *
     * @param reason the failure, as it appears after the arrow
     * @param key the key and nonce the tag was consumed with
     * @return the suffix to append to the row, or null to write no row
     * @since 0.9.72+
     */
    private String decryptWarnSuffix(String reason, SessionKeyAndNonce key) {
        return decryptWarnSuffix(peerKeyOf(key), reason, _context.clock().now());
    }

    /**
     * <p>NS only. For MuxedEngine use only.
     *
     * @param data the encrypted CloveSet to decrypt
     * @param targetPrivateKey private key matching the encryption type of the data
     * @param keyManager holds the session tags and key material used to decrypt
     * @return decrypted data or null on failure
     * @throws DataFormatException if the payload cannot be parsed as a garlic clove set
     * @since 0.9.46
     */
    CloveSet decryptSlow(byte[] data, PrivateKey targetPrivateKey,
                            RatchetSKM keyManager) throws DataFormatException {
        try {
            return x_decryptSlow(data, targetPrivateKey, keyManager);
        } catch (DataFormatException dfe) {
            // The frame is the sender's, not ours. The tag verified before the
            // payload was parsed, so these are the bytes the remote encrypted, and
            // the message already carries the defect in its own block table - "Block
            // 2 type 11 length 732 at offset 916 runs over frame of size 1166". The
            // stack only names call sites this method already knows, so it is
            // debug-only: one malformed New Session from a peer was 30 log lines.
            if (_log.shouldDebug())
                _log.debug("ECIES decryption failed -> " + DataHelper.messageOf(dfe), dfe);
            else if (_log.shouldWarn())
                _log.warn("ECIES decryption failed -> " + DataHelper.messageOf(dfe));
            return NO_CLOVES;
        } catch (Exception e) {
            // Plain line at WARN; the stack is debug-only, so an unexpected
            // fault repeating per message cannot fill the log with frames.
            if (_log.shouldDebug())
                _log.debug("ECIES decryption failed -> " + DataHelper.messageOf(e), e);
            else if (_log.shouldWarn())
                _log.warn("ECIES decryption failed -> " + DataHelper.messageOf(e));
            return NO_CLOVES;
        }
    }

    /**
     * <p>NS only.
     *
     * @param data the encrypted NewSession or NewSession/LeaseSet message
     * @param targetPrivateKey our private key matching the message's encryption type
     * @param keyManager holds the session tags and key material; a null destination
     *                   marks the router variant, NewSession_N
     * @return the decrypted cloves, or null if the data is below the minimum size
     *         for the key type or the decrypt fails
     * @throws DataFormatException if the payload cannot be parsed as a garlic clove set
     * @since 0.9.46
     */
    private CloveSet x_decryptSlow(byte[] data, PrivateKey targetPrivateKey,
                                   RatchetSKM keyManager) throws DataFormatException {
        CloveSet decrypted;
        EncType type = targetPrivateKey.getType();
        int minns = getMinNSSize(type);
        boolean isRouter = keyManager.getDestination() == null;
        if (data.length >= minns || (isRouter && data.length >= MIN_NS_N_SIZE)) {
            if (isRouter) {decrypted = decryptNewSession_N(data, targetPrivateKey, keyManager);}
            else {decrypted = decryptNewSession(data, targetPrivateKey, keyManager);}
            if (decrypted == null) {
                _context.statManager().updateFrequency(STAT_DECRYPT_FAILED);
                // we'll get this a lot on muxed SKM
                if (_log.shouldDebug()) {
                    _log.debug(decryptFailedLine(isRouter, type, data.length, minns));
                }
            } else {
                _context.statManager().updateFrequency(STAT_DECRYPT_NEW_SESSION);
            }
        } else {
            decrypted = null;
            if (_log.shouldDebug()) {
                _log.debug(decryptTooSmallLine(type, data.length, minns));
            }
        }
        return decrypted;
    }

    /**
     * <p>The line for a payload big enough to be a NewSession that still would not
     * decrypt.
     * <p>
     * It ran at info - 1,397 records in ten minutes on a router with a muxed
     * session key manager, where this is the expected outcome of a message
     * addressed to a different key manager - and joined its values with a space
     * instead of the house separator, so "Type: X Data size: N" read as one
     * value. The failure is counted by the frequency stat
     * {@code crypto.eciesAEAD.decryptFailed}, so the record goes to debug with
     * the size that explains it.
     *
     * @param routerOnly true for a router's key manager, whose payload is a bare
     *                   NewSession, false for a destination's, which may carry a LeaseSet
     * @param type the encryption type of our private key
     * @param size the payload size, in bytes
     * @param minSize the smallest payload that could be a NewSession for this
     *                type, in bytes
     * @return the line to log
     * @since 0.9.72+
     */
    static String decryptFailedLine(boolean routerOnly, EncType type, int size, int minSize) {
        return "ECIES decryption of " + (routerOnly ? "a NewSession" : "a NewSession or LeaseSet") +
               " failed -> The payload did not decrypt" +
               "\n* Type: " + type + " * Data size: " + size + " bytes * Minimum: " + minSize + " bytes";
    }

    /**
     * <p>The line for a payload too short to be a NewSession at all - the message is
     * not one we can even attempt to decrypt.
     *
     * @param type the encryption type of our private key
     * @param size the payload size, in bytes
     * @param minSize the smallest payload that could be a NewSession for this
     *                type, in bytes
     * @return the line to log
     * @since 0.9.72+
     */
    static String decryptTooSmallLine(EncType type, int size, int minSize) {
        return "ECIES decryption of a NewSession failed -> The payload is too small" +
               "\n* Type: " + type + " * Data size: " + size + " bytes * Minimum: " + minSize + " bytes";
    }

    /**
     * <p>Verify the encryption type is supported by this engine.
     *
     * @param type the encryption type this engine must be able to handle
     * @throws IllegalArgumentException if type is not one this engine handles
     * @since 0.9.67
     */
    private static void checkType(EncType type) {
        switch(type) {
          case ECIES_X25519:
          case MLKEM512_X25519:
          case MLKEM768_X25519:
          case MLKEM1024_X25519:
              return;
          default:
              throw new IllegalArgumentException("Unsupported key type " + type);
        }
    }

    /**
     * <p>The Noise handshake pattern for the given encryption type.
     *
     * @param type the encryption type to select a handshake pattern for
     * @return IK for X25519, or IKHFS_n for the matching ML-KEM hybrid type
     * @throws IllegalArgumentException if no pattern is defined for the type
     * @since 0.9.67
     */
    private static NoiseInit.PatternID getNoisePattern(EncType type) {
        switch(type) {
          case ECIES_X25519:
              return NoiseInit.PatternID.IK;
          case MLKEM512_X25519:
              return NoiseInit.PatternID.IKHFS_512;
          case MLKEM768_X25519:
              return NoiseInit.PatternID.IKHFS_768;
          case MLKEM1024_X25519:
              return NoiseInit.PatternID.IKHFS_1024;
          default:
              throw new IllegalArgumentException("No pattern for " + type);
        }
    }

    /**
     * <p>The hybrid key factory for the given encryption type, or null if not a hybrid type.
     *
     * @param type the hybrid encryption type to get a key factory for
     * @return the hybrid key factory
     * @since 0.9.67, public since 0.9.69 for transports
     */
    public KeyFactory getHybridKeyFactory(EncType type) {
        switch(type) {
          case MLKEM512_X25519:
              return MLKEM.MLKEM512KeyFactory;
          case MLKEM768_X25519:
              // non-threaded
              //return MLKEM.MLKEM768KeyFactory;
              // threaded, start on demand for now
              synchronized(this) {
                  // too late to start a thread
                  if (_isShutdown)
                      return MLKEM.MLKEM768KeyFactory;
                  if (_mlkem768Thread == null) {
                      _mlkem768Thread = new MLKEMKeyFactory(_context, EncType.MLKEM768_X25519_INT);
                      _mlkem768Thread.start();
                  }
                  return _mlkem768Thread;
              }
          case MLKEM1024_X25519:
              return MLKEM.MLKEM1024KeyFactory;
          default:
              return null;
        }
    }

    /**
     * <p>The minimum New Session message size for the given encryption type.
     * <p>Package-visible so {@link MuxedPQEngine} gates its own PQ attempt on the
     * same number instead of carrying a second copy of the table.
     *
     * @param type the encryption type whose New Session minimum is wanted
     * @return the minimum new-session message size in bytes for this type
     * @throws IllegalArgumentException if no minimum is defined for the type
     * @since 0.9.67
     */
    static int getMinNSSize(EncType type) {
        switch(type) {
          case ECIES_X25519:
              return MIN_NS_SIZE;
          case MLKEM512_X25519:
              return MIN_NS_MLKEM512_SIZE;
          case MLKEM768_X25519:
              return MIN_NS_MLKEM768_SIZE;
          case MLKEM1024_X25519:
              return MIN_NS_MLKEM1024_SIZE;
          default:
              throw new IllegalArgumentException("No pattern for " + type);
        }
    }

    /**
     * <p>The minimum New Session Reply message size for the given encryption type.
     *
     * @param type the encryption type whose reply minimum is wanted
     * @return the minimum new-session-reply message size in bytes for this type
     * @throws IllegalArgumentException if no minimum is defined for the type
     * @since 0.9.67
     */
    private static int getMinNSRSize(EncType type) {
        switch(type) {
          case ECIES_X25519:
              return MIN_NSR_SIZE;
          case MLKEM512_X25519:
              return MIN_NSR_MLKEM512_SIZE;
          case MLKEM768_X25519:
              return MIN_NSR_MLKEM768_SIZE;
          case MLKEM1024_X25519:
              return MIN_NSR_MLKEM1024_SIZE;
          default:
              throw new IllegalArgumentException("No pattern for " + type);
        }
    }

    /**
     * <p>The lease set key types that go with the given encryption type.
     *
     * @param type the encryption type to map to a lease set key set
     * @return the {@link LeaseSetKeys} set for that type, one of SET_EC, SET_PQ1,
     *         SET_PQ2 or SET_PQ3
     * @throws IllegalArgumentException if no set is defined for the type
     * @since 0.9.67
     */
    private static Set<EncType> getEncTypeSet(EncType type) {
        switch(type) {
          case ECIES_X25519:
              return LeaseSetKeys.SET_EC;
          case MLKEM512_X25519:
              return LeaseSetKeys.SET_PQ1;
          case MLKEM768_X25519:
              return LeaseSetKeys.SET_PQ2;
          case MLKEM1024_X25519:
              return LeaseSetKeys.SET_PQ3;
          default:
              throw new IllegalArgumentException("No pattern for " + type);
        }
    }

    /**
     * <p>Scenario 1: New Session Message - the NS shape of the class javadoc,
     * whose handshake block is 80 bytes ECIES-encrypted and whose payload starts
     * with a 7 byte datetime block.
     *
     * @param data 103 bytes minimum
     * @param targetPrivateKey our private key matching the message's encryption type
     * @param keyManager holds the ephemeral-key replay cache and receives the new
     *                   session on success
     * @return the decrypted cloves, null if the Elligator2 decode or the handshake
     *         fails, or an empty set for a replayed key or a payload with no garlic
     * @throws DataFormatException if the decrypted payload blocks cannot be parsed
     */
    private CloveSet decryptNewSession(byte[] data, PrivateKey targetPrivateKey, RatchetSKM keyManager)
                                     throws DataFormatException {
        // Elg2
        byte[] xx = new byte[KEYLEN];
        System.arraycopy(data, 0, xx, 0, KEYLEN);
        // Replay check on the raw encoded key, before paying for Elligator2
        // (3 modPows) plus DH plus AEAD. Check only - the entry is added on
        // success below, so a retransmission after a failed attempt (e.g. a
        // tag race) is not blocked.
        if (keyManager.isDuplicateRaw(xx)) {
            if (_log.shouldWarn())
                // The key by its first six bytes, not the whole 43-character base64:
                // the console linkifier parses only a bracketed 6- or 8-character
                // hash, and this is neither - a full digest is dead text that also
                // pushes the finding off the row.
                _log.warn("Duplicate raw ephemeral key in Inbound NewSession -> Dropping the handshake" +
                          " * Key: " + Base64.encode(xx, 0, 6));
            return NO_CLOVES;
        }
        // decode corrupts last byte, save for restore below
        byte xx31 = xx[KEYLEN - 1];
        PublicKey pk = Elligator2.decode(xx);
        if (pk == null) {
            // very unlikely
            if (_log.shouldDebug())
                _log.debug("Decoding failure for NewSession -> No PublicKey");
            data[KEYLEN - 1] = xx31;
            return null;
        }
        // fast MSB check for key < 2^255
        if ((pk.getData()[KEYLEN - 1] & 0x80) != 0) {
            if (_log.shouldDebug())
                _log.debug("Decoding failure for NewSession -> Bad PublicKey (wrong length)");
            data[KEYLEN - 1] = xx31;
            return null;
        }

        // rewrite in place, must restore below on failure
        System.arraycopy(pk.getData(), 0, data, 0, KEYLEN);

        HandshakeState state;
        EncType type = targetPrivateKey.getType();
        NoiseInit.PatternID pattern = null;
        try {
            pattern = getNoisePattern(type);
            // Bob does not need a key factory
            state = new HandshakeState(pattern, HandshakeState.RESPONDER, _edhThread);
        } catch (GeneralSecurityException gse) {
            if (_log.shouldWarn()) {
                _log.warn("Handshake initialization failed -> Failing handshake" +
                          " * Pattern: " + pattern + " * Type: " + type + Log.errorWords(gse));
            }
            throw new IllegalStateException("Bad protocol - Pattern: " + pattern +
                                          " Type: " + type, gse);
        }
        state.getLocalKeyPair().setKeys(targetPrivateKey.getData(), 0,
                                        targetPrivateKey.toPublic().getData(), 0);
        state.start();
        if (_log.shouldDebug())
            _log.debug("State before decrypting NewSession: " + state);

        int payloadlen = data.length - (KEYLEN + KEYLEN + MACLEN + MACLEN);
        DHState hyb = state.getRemoteHybridKeyPair();
        if (hyb != null) {
            payloadlen -= hyb.getPublicKeyLength() + MACLEN;
        }
        byte[] payload = new byte[payloadlen];
        try {
            state.readMessage(data, 0, data.length, payload, 0);
        } catch (GeneralSecurityException gse) {
            // we'll get this a lot on muxed SKM
            // logged at INFO in caller
            if (_log.shouldDebug()) {
                String failureType = gse.getMessage();
                if (failureType != null) {
                    if (failureType.contains("MAC") || failureType.contains("mac")) {
                        failureType = "MAC verification failed";
                    } else if (failureType.contains("decrypt") || failureType.contains("Decrypt")) {
                        failureType = "Decryption failed";
                    } else if (failureType.contains("length") || failureType.contains("size")) {
                        failureType = "Invalid data length";
                    } else {
                        failureType = "Cryptographic error: " + failureType;
                    }
                } else {
                    failureType = "Unknown cryptographic error";
                }
                _log.debug("NewSession decryption failure -> " + failureType +
                           "\n* State at failure: " + state, gse);
            }
            // restore original data for subsequent ElG attempt
            System.arraycopy(xx, 0, data, 0, KEYLEN - 1);
            data[KEYLEN - 1] = xx31;
            state.destroy();
            return null;
        }
        // bloom filter here based on ephemeral key
        // or should we do it based on apparent elg2-encoded key
        // at the very top, to prevent excess DH resource usage?
        // But that would put everything in the bloom filter.
        if (keyManager.isDuplicate(pk)) {
            if (_log.shouldWarn())
                _log.warn("Duplicate ephemeral key in Inbound NewSession -> Dropping the handshake" +
                          " * Key: " + Base64.encode(pk.getData(), 0, 6));
            state.destroy();
            return NO_CLOVES;
        }
        // Also remember the raw encoding, so a replay of this exact packet
        // is caught by the pre-decode check at the top next time.
        keyManager.addRaw(xx);

        // payload
        if (payloadlen == 0) {
            // disallowed, datetime block required
            if (_log.shouldWarn())
                _log.warn("Zero length payload in NewSession");
            state.destroy();
            return NO_CLOVES;
        }
        PLCallback pc = new PLCallback();
        try {
            int blocks = RatchetPayload.processPayload(_context, pc, payload, 0, payload.length, true);
            if (_log.shouldDebug())
                _log.debug("Processed " + blocks + " blocks in Inbound NewSession");
        } catch (DataFormatException e) {
            state.destroy();
            throw e;
        } catch (Exception e) {
            state.destroy();
            throw new DataFormatException("NewSession payload error", e);
        }

        if (pc.datetime == 0) {
            // disallowed, datetime block required
            if (_log.shouldWarn())
                _log.warn("No datetime block in Inbound NewSession");
            state.destroy();
            return NO_CLOVES;
        }

        if (pc.cloveSet.isEmpty()) {
            // this is legal
            if (_log.shouldDebug())
                _log.debug("No garlic block in NewSession payload");
            state.destroy();
            return NO_CLOVES;
        }

        byte[] alicePK = new byte[KEYLEN];
        state.getRemotePublicKey().getPublicKey(alicePK, 0);
        if (_log.shouldDebug()) {
            _log.debug("NewSession decryption success -> Peer key: " + Base64.encode(alicePK, 0, 6));
            _log.debug("State after decrypting NewSession: " + state);
        }
        if (Arrays.equals(alicePK, NULLPK)) {
            state.destroy();
        } else {
            // tell the SKM
            PublicKey alice = new PublicKey(type, alicePK);
            keyManager.createSession(alice, null, state, null);
            setResponseTimerNS(alice, pc.cloveSet, keyManager);
        }

        int num = pc.cloveSet.size();
        GarlicClove[] arr = new GarlicClove[num];
        // msg id and expiration not checked in GarlicMessageReceiver
        return new CloveSet(pc.cloveSet.toArray(arr), Certificate.NULL_CERT, 0, pc.datetime);
    }

    /**
     * <p>Scenario 1A: New Session Message Anonymous - the NS-N shape of the class
     * javadoc, whose payload starts with a 7 byte datetime block.
     *
     * @param data 55 bytes minimum
     * @param targetPrivateKey our private key matching the message's encryption type
     * @param keyManager holds the ephemeral-key replay cache checked before the DH work
     * @return the decrypted cloves, null if the key or the handshake check fails,
     *         or an empty set for a replayed key or a payload with no garlic
     * @throws DataFormatException if the decrypted payload blocks cannot be parsed
     * @since 0.9.49
     */
    private CloveSet decryptNewSession_N(byte[] data, PrivateKey targetPrivateKey, RatchetSKM keyManager)
                                     throws DataFormatException {
        // fast MSB check for key < 2^255
        if ((data[KEYLEN - 1] & 0x80) != 0) {
            if (_log.shouldDebug())
                _log.debug("Bad public key in the Noise N handshake");
            return null;
        }
        // Replay check before DH/AEAD work, see decryptNewSession() above.
        // Check only - added on success below.
        if (keyManager.isDuplicateRaw(data)) {
            if (_log.shouldWarn())
                _log.warn("Duplicate raw ephemeral key in a Noise N handshake -> Dropping the handshake" +
                          " * Key: " + Base64.encode(data, 0, 6));
            return NO_CLOVES;
        }

        HandshakeState state;
        try {
            state = new HandshakeState(NoiseInit.PatternID.N_NO_RESPONSE, HandshakeState.RESPONDER, _context.commSystem().getXDHFactory());
        } catch (GeneralSecurityException gse) {
            throw new IllegalStateException("Bad protocol", gse);
        }
        state.getLocalKeyPair().setKeys(targetPrivateKey.getData(), 0,
                                        targetPrivateKey.toPublic().getData(), 0);
        state.start();
        if (_log.shouldDebug())
            _log.debug("State before decrypting NewSession: " + state);

        int payloadlen = data.length - (KEYLEN + MACLEN);
        byte[] payload = new byte[payloadlen];
        try {
            state.readMessage(data, 0, data.length, payload, 0);
        } catch (GeneralSecurityException gse) {
            // we'll get this a lot from very old routers
            // logged at INFO in caller
            if (_log.shouldDebug())
                _log.debug("Decrypt failed in the Noise N handshake, state at failure: " + state, gse);
            state.destroy();
            return null;
        }
        // bloom filter here based on ephemeral key
        byte[] xx = new byte[KEYLEN];
        System.arraycopy(data, 0, xx, 0, KEYLEN);
        PublicKey pk = new PublicKey(EncType.ECIES_X25519, xx);
        if (keyManager.isDuplicate(pk)) {
            if (_log.shouldWarn())
                _log.warn("Duplicate ephemeral key in a Noise N handshake -> Dropping the handshake" +
                          " * Key: " + Base64.encode(pk.getData(), 0, 6));
            state.destroy();
            return NO_CLOVES;
        }
        // Remember the raw bytes for the pre-check at the top, see above.
        keyManager.addRaw(xx);

        // payload
        if (payloadlen == 0) {
            // disallowed, datetime block required
            if (_log.shouldWarn())
                _log.warn("Zero length payload in a Noise N handshake");
            state.destroy();
            return NO_CLOVES;
        }
        PLCallback pc = new PLCallback();
        try {
            int blocks = RatchetPayload.processPayload(_context, pc, payload, 0, payload.length, true);
            if (_log.shouldDebug())
                _log.debug("Processed " + blocks + " blocks in an inbound Noise N handshake");
        } catch (DataFormatException e) {
            state.destroy();
            throw e;
        } catch (Exception e) {
            state.destroy();
            throw new DataFormatException("Noise N payload error", e);
        }

        if (pc.datetime == 0) {
            // disallowed, datetime block required
            if (_log.shouldWarn())
                _log.warn("No datetime block in an inbound Noise N handshake");
            state.destroy();
            return NO_CLOVES;
        }

        if (pc.cloveSet.isEmpty()) {
            // this is legal ?
            if (_log.shouldDebug())
                _log.debug("No garlic block in the Noise N payload");
            state.destroy();
            return NO_CLOVES;
        }

        if (_log.shouldDebug()) {
            _log.debug("Noise N handshake decrypted successfully");
        }
        state.destroy();

        int num = pc.cloveSet.size();
        GarlicClove[] arr = new GarlicClove[num];
        // msg id and expiration not checked in GarlicMessageReceiver
        return new CloveSet(pc.cloveSet.toArray(arr), Certificate.NULL_CERT, 0, pc.datetime);
    }

    /**
     * <p>Scenario 2: New Session Reply Message - the NSR shape of the class
     * javadoc, whose handshake block is 56 bytes.
     *
     * @param tag 8 bytes, same as first 8 bytes of data
     * @param st the session tag object built from those 8 bytes, for the log lines
     * @param data 72 bytes minimum
     * @param key the key and nonce the tag was consumed with, for the log lines
     * @param oldState will be cloned here, then destroyed on failure. If Noise has
     *                 already destroyed it, the reply cannot continue the chain and
     *                 this method reports it and returns null
     * @param keyManager the session key manager for this handshake
     * @return the decrypted cloves, null if the state clone, an already destroyed
     *         state, the Elligator2 decode or part 1 fails, or an empty set if the
     *         payload MAC fails or the payload has no garlic block
     * @throws DataFormatException if the decrypted payload blocks cannot be parsed
     */
    private CloveSet decryptNewSessionReply(byte[] tag, RatchetSessionTag st, byte[] data,
                                            SessionKeyAndNonce key, HandshakeState oldState,
                                            RatchetSKM keyManager) throws DataFormatException {
        HandshakeState state;
        try {
            state = oldState.clone();
        } catch (CloneNotSupportedException e) {
            if (_log.shouldWarn()) {
                String suffix = decryptWarnSuffix("State clone failed", key);
                if (suffix != null) {
                    _log.warn(Log.placeTally(nsrFailureLine("State clone failed", st, key) +
                                              Log.errorWords(e), suffix));
                }
            }
            return null;
        } catch (IllegalStateException e) {
            // Noise's clone() throws this on a state it has already torn down, and
            // its whole message is the single word "destroyed". Left to the caller's
            // generic catch, that word was the entire finding on 126 rows in 46
            // minutes, with no tag, no peer and no per-peer suppression. The state
            // is destroyed when an earlier attempt on it failed, or when another
            // handshake to the same peer won the race and the loser's state was
            // torn down - either way the ratchet chain cannot be continued and the
            // reply is dropped. Plain line at WARN, the stack is debug-only.
            if (_log.shouldDebug()) {
                _log.debug(nsrFailureLine(NSR_STATE_DESTROYED, st, key), e);
            } else if (_log.shouldWarn()) {
                String suffix = decryptWarnSuffix(NSR_STATE_DESTROYED, key);
                if (suffix != null) {
                    _log.warn(nsrWarnLine(NSR_STATE_DESTROYED, st, key, suffix));
                }
            }
            return null;
        }

        // part 1 - handshake
        byte[] yy = new byte[KEYLEN];
        System.arraycopy(data, TAGLEN, yy, 0, KEYLEN);
        // decode corrupts last byte, save for restore below
        byte yy31 = yy[KEYLEN - 1];
        PublicKey k = Elligator2.decode(yy);
        if (k == null) {
            // very unlikely
            if (_log.shouldWarn()) {
                String suffix = decryptWarnSuffix("Ephemeral key did not decode", key);
                if (suffix != null) {
                    _log.warn(nsrWarnLine("Ephemeral key did not decode", st, key, suffix));
                }
            }
            data[TAGLEN + KEYLEN - 1] = yy31;
            state.destroy();
            return null;
        }
        if (_log.shouldDebug())
            _log.debug("State before decryption of NewSessionReply: " + state);
        // rewrite in place, must restore below on failure
        System.arraycopy(k.getData(), 0, data, TAGLEN, KEYLEN);
        state.mixHash(tag, 0, TAGLEN);
        if (_log.shouldDebug())
            _log.debug("State after mixhash tag before decryption of NewSessionReply: " + state);
        int tmplen = 48;
        DHState hyb = state.getRemoteHybridKeyPair();
        if (hyb != null) {
            tmplen += hyb.getPublicKeyLength() + MACLEN;
        }
        try {
            state.readMessage(data, 8, tmplen, ZEROLEN, 0);
        } catch (GeneralSecurityException gse) {
            String suffix = _log.shouldWarn() ? decryptWarnSuffix("MAC check failed on part 1", key) : null;
            if (suffix != null) {
                // The AEAD tag exception carries no message on most JDKs, so the
                // reason is written here and the message is only added when it says
                // something.
                String why = gse.getMessage() != null && !gse.getMessage().isEmpty()
                             ? "\n* Error: " + gse.getMessage() : "";
                if (_log.shouldWarn())
                    _log.warn(Log.placeTally(nsrFailureLine("MAC check failed on part 1", st, key) + why,
                                             suffix));
            }
            if (_log.shouldDebug()) {_log.debug("State at failure: " + state);}
            // restore original data for subsequent ElG attempt
            // unlikely since we already matched the tag
            System.arraycopy(yy, 0, data, TAGLEN, KEYLEN - 1);
            data[TAGLEN + KEYLEN - 1] = yy31;
            state.destroy();
            return null;
        }
        if (_log.shouldDebug())
            _log.debug("State after decrypting NewSessionReply: " + state);

        // split()
        // Noise does it too but it trashes the keys
        SplitKeys split = new SplitKeys(state, _hkdf);
        CipherStatePair ckp = state.split();
        CipherState rcvr = ckp.getReceiver();
        byte[] hash = state.getHandshakeHash();

        // part 2 - payload
        byte[] encpayloadkey = new byte[32];
        _hkdf.calculate(split.k_ba.getData(), ZEROLEN, INFO_6, encpayloadkey);
        rcvr.initializeKey(encpayloadkey, 0);
        int off = TAGLEN + KEYLEN + MACLEN;
        int plen = data.length - (TAGLEN + KEYLEN + MACLEN + MACLEN);
        if (hyb != null) {
            int len = hyb.getPublicKeyLength() + MACLEN;
            off += len;
            plen -= len;
        }
        byte[] payload = new byte[plen];
        try {
            rcvr.decryptWithAd(hash, data, off, payload, 0, plen + MACLEN);
        } catch (GeneralSecurityException gse) {
            if (_log.shouldWarn()) {
                boolean gseNotNull = gse.getMessage() != null && !gse.getMessage().equals("null");
                _log.warn("Decryption failure of NewSessionReply part 2" +
                          (gseNotNull ? " (General Security Exception: " + DataHelper.messageOf(gse) + ")" : ""));
                if (_log.shouldDebug()) {_log.debug("State at failure: " + state);}
            }
            state.destroy();
            return NO_CLOVES;
        }

        PLCallback pc;
        if (payload.length == 0) {
            // this is legal
            pc = null;
            if (_log.shouldDebug())
                _log.debug("Zero length payload in Inbound NewSessionReply");
        } else {
            pc = new PLCallback();
            try {
                int blocks = RatchetPayload.processPayload(_context, pc, payload, 0, payload.length, false);
                if (_log.shouldDebug())
                    _log.debug("Processed " + blocks + " blocks in Inbound NewSessionReply");
            } catch (DataFormatException e) {
                state.destroy();
                throw e;
            } catch (Exception e) {
                state.destroy();
                throw new DataFormatException("NewSessionReply payload error", e);
            }
        }

        byte[] bobPK = new byte[KEYLEN];
        state.getRemotePublicKey().getPublicKey(bobPK, 0);
        if (_log.shouldDebug())
            _log.debug("NewSessionReply decryption success -> Peer key: " + Base64.encode(bobPK, 0, 6));
        if (Arrays.equals(bobPK, NULLPK)) {
            // A reply that carries an all-zero static key cannot name a
            // session we hold: we never publish a zero static key, and
            // x_encrypt() refuses to encrypt to one, so there is no valid
            // peer to attach this handshake to. Drop the handshake rather
            // than registering a session under an unusable key.
            if (_log.shouldWarn())
                _log.warn("NewSessionReply reply to zero static key NewSession");
            state.destroy();
            return NO_CLOVES;
        }

        // tell the SKM
        PublicKey bob = new PublicKey(keyManager.getType(), bobPK);
        keyManager.updateSession(bob, oldState, state, null, split);

        if (pc == null)
            return NO_CLOVES;
        if (pc.cloveSet.isEmpty()) {
            // this is legal
            if (_log.shouldDebug())
                _log.debug("No garlic block in NewSessionReply payload");
            return NO_CLOVES;
        }
        int num = pc.cloveSet.size();
        GarlicClove[] arr = new GarlicClove[num];
        // msg id and expiration not checked in GarlicMessageReceiver
        CloveSet rv = new CloveSet(pc.cloveSet.toArray(arr), Certificate.NULL_CERT, 0, pc.datetime);
        setResponseTimer(bob, pc.cloveSet, keyManager);
        return rv;
    }

    /**
     * <p>Scenario 3: Existing Session Message - the ES shape of the class javadoc.
     * <p>
     * If anything doesn't match up in decryption, it returns null
     *
     * @param tag 8 bytes for ad, same as first 8 bytes of data
     * @param data 24 bytes minimum, first 8 bytes will be skipped
     * @param key the session key and nonce the key manager holds for that tag
     * @param _targetPrivateKey our private key, unused as the session key is set up
     * @param keyManager for ack callbacks
     * @return the decrypted cloves, null if the MAC check fails, or an empty set if
     *         the payload is empty or carries no garlic block
     * @throws DataFormatException if the decrypted payload blocks cannot be parsed
     */
    private CloveSet decryptExistingSession(byte[] tag, byte[] data, SessionKeyAndNonce key,
                                            PrivateKey _targetPrivateKey, RatchetSKM keyManager)
                                          throws DataFormatException {
        int nonce = key.getNonce();
        // this decrypts in-place
        String failure = decryptAEADBlock(tag, data, TAGLEN, data.length - TAGLEN, key, nonce);
        if (failure != null) {
            if (_log.shouldWarn()) {
                String peerKey = peerKeyOf(key);
                String suffix = decryptWarnSuffix(peerKey, failure, _context.clock().now());
                if (suffix != null) {
                    _log.warn(Log.placeTally(existingSessionFailureRow(tag, peerKey, failure),
                                             suffix));
                }
            }
            return null;
        }
        if (data.length == TAGLEN + MACLEN) {
            // legal?
            if (_log.shouldWarn())
                _log.warn("Zero length payload in ExistingSession");
            return NO_CLOVES;
        }
        PublicKey remote = key.getRemoteKey();
        PLCallback pc = new PLCallback(keyManager, remote);
        try {
            int blocks = RatchetPayload.processPayload(_context, pc, data, TAGLEN, data.length - (TAGLEN + MACLEN), false);
            if (_log.shouldDebug())
                _log.debug("Processed " + blocks + " blocks in Inbound ExistingSession");
        } catch (DataFormatException e) {
            throw e;
        } catch (Exception e) {
            throw new DataFormatException("ExistingSession payload error", e);
        }
        boolean shouldAck = false;
        if (pc.nextKeys != null) {
            for (NextSessionKey nextKey : pc.nextKeys) {
                keyManager.nextKeyReceived(remote, nextKey);
                if (!nextKey.isReverse())
                    shouldAck = true;
            }
        }
        if (pc.ackRequested) {
            keyManager.ackRequested(remote, key.getID(), nonce);
            shouldAck = true;
        }
        if (shouldAck) {
            setResponseTimer(remote, pc.cloveSet, keyManager);
        }
        if (pc.cloveSet.isEmpty()) {
            // this is legal
            if (_log.shouldDebug())
                _log.debug("No Garlic block in ExistingSession payload");
            return NO_CLOVES;
        }
        int num = pc.cloveSet.size();
        GarlicClove[] arr = new GarlicClove[num];
        // msg id and expiration not checked in GarlicMessageReceiver
        return new CloveSet(pc.cloveSet.toArray(arr), Certificate.NULL_CERT, 0, pc.datetime);
    }

    /** <p>Per-thread ChaCha-Poly cipher state, reused to avoid per-decrypt allocation. */
    private static final ThreadLocal<ChaChaPolyCipherState> _chachaLocal = ThreadLocal.withInitial(ChaChaPolyCipherState::new);

    /**
     * <p>With optional AD. Decrypts IN PLACE. Decrypted data will be at
     * encrypted[offset:offset + len - 16].
     *
     * @param ad optional associated data, may be null
     * @param encrypted the ciphertext, overwritten in place with the plaintext
     * @param offset where the ciphertext starts in encrypted
     * @param encryptedLen bytes to decrypt at offset, including the 16-byte MAC
     * @param key the 32-byte ChaCha20-Poly1305 key to decrypt with
     * @param n the nonce for this message, taken from the session key's counter
     * @return null if the MAC verified and the data was decrypted in place, otherwise the
     *         words for why it did not, from {@link #aeadFailureWords}
     */
    private String decryptAEADBlock(byte[] ad, byte[] encrypted, int offset, int encryptedLen, SessionKey key,
                                    long n) {
        ChaChaPolyCipherState chacha = _chachaLocal.get();
        chacha.initializeKey(key.getData(), 0);
        chacha.setNonce(n);
        try {
            chacha.decryptWithAd(ad, encrypted, offset, encrypted, offset, encryptedLen);
            return null;
        } catch (GeneralSecurityException e) {
            // Silent on purpose. This method knows the cipher failure and nothing about the
            // message it came from, and a row worth reading has to name the peer - only the
            // caller can do that. It used to write its own WARN, so one failed message cost
            // two rows, 48 of them for 24 failures in one second.
            return aeadFailureWords(e);
        } finally {
            chacha.destroy();
        }
    }

    /**
     * <p>Words for why an AEAD block refused to decrypt, from the exception the cipher
     * threw.
     * <p>The message alone is not enough. {@link AEADBadTagException} carries no message at
     * all, so the mapping that read only the message fell through to "AEAD unknown error"
     * for the one failure that says the most - the MAC did not verify - and all 24 rows of
     * one burst read that way. The exception type is checked first; the message only
     * separates the cases the type leaves open.
     *
     * @param e the failure from the cipher, never null
     * @return the reason, capitalized, to sit after the arrow, never null
     * @since 0.9.72+
     */
    static String aeadFailureWords(GeneralSecurityException e) {
        if (e instanceof AEADBadTagException) {return "MAC check failed";}
        String msg = e.getMessage();
        if (msg == null || msg.isEmpty())
            {return "Cipher failure with no reason (" + e.getClass().getSimpleName() + ')';}
        if (msg.contains("MAC") || msg.contains("mac")) {return "MAC check failed";}
        if (msg.contains("decrypt") || msg.contains("Decrypt")) {return "Payload did not decrypt";}
        if (msg.contains("nonce") || msg.contains("Nonce")) {return "Nonce error";}
        return "Cipher error: " + msg;
    }

    /**
     * <p>The one row for an existing-session message that would not decrypt.
     * <p>Two rows used to describe one message: the cipher helper wrote the crypto failure
     * and this caller then wrote "Decryption of ExistingSession failed", which repeated the
     * first row and added nothing to it. Neither named anyone. 24 failures in under a second
     * cost 48 rows and left the reader with nothing to act on, because the row never said
     * which session broke. The tag and the peer's static key are what make it worth writing.
     *
     * @param tag the 8 bytes of tag the message was addressed to, the first bytes of the
     *            ciphertext, may be null or short
     * @param peerKey the peer's static-key fingerprint, from {@link #peerKeyOf}
     * @param reason the failure, capitalized, from {@link #aeadFailureWords}
     * @return the row, on the house segments, never null
     * @since 0.9.72+
     */
    static String existingSessionFailureRow(byte[] tag, String peerKey, String reason) {
        return "ExistingSession did not decrypt -> " + reason +
               " * Tag: " + tagFingerprint(tag) + " * Peer key: " + peerKey;
    }

    /**
     * <p>Six bytes of the message's tag as eight Base 64 characters - enough to match one
     * broken session across rows without putting a live key in the log.
     * <p>
     * Unbracketed, as {@link RatchetSessionTag#fingerprint()} is: eight characters of I2P
     * Base 64 is exactly the shape the console log viewer parses as a lease-set hash, and the
     * link it builds points at a destination that does not exist.
     *
     * @param tag the tag bytes, may be null or shorter than six
     * @return the eight-character prefix, or {@code unknown} when there are not six bytes
     *         to take
     * @since 0.9.72+
     */
    static String tagFingerprint(byte[] tag) {
        return tag != null && tag.length >= 6 ? Base64.encode(tag, 0, 6) : "unknown";
    }


    /**
     * <p>Encrypt the data to the target using the given key and deliver the specified tags
     * No new session key
     * This is the one called from GarlicMessageBuilder and is the primary entry point.
     *
     * @param cloves the cloves to encrypt and send
     * @param target public key to which the data should be encrypted.
     * @param to destination to encrypt for, required when priv is non-null
     * @param priv local private key to encrypt with, from the leaseset
     *             may be null for anonymous (N-in-IK)
     *
     * @param keyManager session key manager, required when priv is non-null
     * @param callback may be null, if non-null an ack will be requested (except NS/NSR),
     *                 not used when priv is null
     *
     * @return encrypted data or null on failure
     */
    public byte[] encrypt(CloveSet cloves, PublicKey target, Destination to, PrivateKey priv,
                          RatchetSKM keyManager,
                          ReplyCallback callback) {
        try {
            return x_encrypt(cloves, target, to, priv, keyManager, callback);
        } catch (Exception e) {
            _log.error("ECIES encryption error", e);
            return null;
        }
    }

    /**
     * <p>Encrypt the cloves to the target, selecting New Session, New Session Reply, or Existing
     * Session encryption as appropriate.
     *
     * @param cloves the cloves to encrypt and send
     * @param target the peer's static public key to encrypt to, never the all-zero key
     * @param to destination to encrypt for, required when priv is non-null
     * @param priv local private key to encrypt with, from the leaseset
     *             may be null for anonymous (N-in-IK)
     *
     * @param keyManager session key manager, required when priv is non-null
     * @param callback may be null, not used when priv is null
     * @return the encrypted message, or null if the target is the all-zero key or
     *         the selected scheme fails
     */
    private byte[] x_encrypt(CloveSet cloves, PublicKey target, Destination to, PrivateKey priv,
                             RatchetSKM keyManager,
                             ReplyCallback callback) {
        checkType(target.getType());
        if (Arrays.equals(target.getData(), NULLPK)) {
            if (_log.shouldWarn())
                _log.warn("Zero static key target");
            return null;
        }
        if (priv == null) {
            if (_log.shouldDebug())
                _log.debug("Encrypting as Null -> Target: " + target);
            // N-in-IK, used for anonymous garlic messages
            return encryptNewSession(cloves, target);
        }
        RatchetEntry re = keyManager.consumeNextAvailableTag(target);
        if (re == null) {
            if (_log.shouldDebug())
                _log.debug("Encrypting as NewSession -> Target: " + target);
            return encryptNewSession(cloves, target, to, priv, keyManager, callback);
        }

        HandshakeState state = re.key.getHandshakeState();
        if (state != null) {
            try {
                state = state.clone();
            } catch (CloneNotSupportedException e) {
                if (_log.shouldWarn())
                    _log.warn("ECIES encryption failed -> Cloning handshake state failed" +
                              Log.errorWords(e));
                return null;
            }
            if (_log.shouldDebug())
                _log.debug("Encrypting a NewSessionReply -> Peer: " + RatchetSKM.peerKeyLabel(target) +
                           " * Tag: " + re.tag.fingerprint());
            return encryptNewSessionReply(cloves, target, state, re.tag, keyManager, callback);
        }
        if (_log.shouldDebug())
            _log.debug("Encrypting an Existing Session message -> Peer: " + RatchetSKM.peerKeyLabel(target) +
                       " * Nonce: " + re.key.getNonce() + " * Tag: " + re.tag.fingerprint());
        byte[] rv = encryptExistingSession(cloves, target, re, callback, keyManager);
        if (rv == null) {
            if (_log.shouldWarn())
                _log.warn("ECIES encryption of an Existing Session message failed -> Nothing returned to send" +
                          " * Peer: " + RatchetSKM.peerKeyLabel(target));
        } else if (_log.shouldDebug())
            _log.debug("Encrypting an Existing Session message -> Encrypted it" +
                       "\n* Peer: " + RatchetSKM.peerKeyLabel(target) +
                       " * Nonce: " + re.key.getNonce() + " * Tag: " + re.tag.fingerprint() +
                       (re.nextForwardKey != null ? re.nextForwardKey.toString("Forward key") : "") +
                       (re.nextReverseKey != null ? re.nextReverseKey.toString("Reverse key") : "") +
                       " * Result: " + rv.length + " bytes");
        return rv;
    }

    /**
     * <p>Scenario 1: New Session Message - the NS shape of the class javadoc,
     * whose handshake block is 80 bytes ECIES-encrypted.
     *
     * @param cloves the cloves to encrypt and send
     * @param target the peer's static public key to encrypt to
     * @param to destination to encrypt for, required when priv is non-null
     * @param priv local private key to encrypt with, from the leaseset
     *             may be null for anonymous (N-in-IK)
     *
     * @param keyManager session key manager, required when priv is non-null
     * @param callback may be null, not used when priv is null
     * @return the encrypted NewSession message, or null if the handshake or the
     *         Elligator2 encoding fails
     */
    private byte[] encryptNewSession(CloveSet cloves, PublicKey target, Destination to, PrivateKey priv,
                                     RatchetSKM keyManager,
                                     ReplyCallback callback) {
        EncType type = target.getType();
        if (priv == null || type != priv.getType()) {
            throw new IllegalArgumentException("Key mismatch " + target + ' ' + priv);
        }
        HandshakeState state;

        try {
            NoiseInit.PatternID pattern = getNoisePattern(target.getType());
            state = new HandshakeState(pattern, HandshakeState.INITIATOR, _edhThread, getHybridKeyFactory(type));
        } catch (GeneralSecurityException gse) {
            throw new IllegalStateException("Bad protocol", gse);
        }

        state.getRemotePublicKey().setPublicKey(target.getData(), 0);
        state.getLocalKeyPair().setKeys(priv.getData(), 0, priv.toPublic().getData(), 0);
        state.start();
        if (_log.shouldDebug()) {
            _log.debug("State before encrypting NewSession: " + state);
        }

        byte[] payload = createPayload(cloves, cloves.getExpiration(), NS_OVERHEAD);

        int enclen = KEYLEN + KEYLEN + MACLEN + payload.length + MACLEN;
        DHState hyb = state.getLocalHybridKeyPair();
        if (hyb != null) {
            enclen += hyb.getPublicKeyLength() + MACLEN;
        }
        byte[] enc = new byte[enclen];
        try {
            state.writeMessage(enc, 0, payload, 0, payload.length);
        } catch (GeneralSecurityException gse) {
            if (_log.shouldWarn()) {_log.warn("Encrypting NewSession message failed -> Sending nothing" +
                                      Log.errorWords(gse));}
            state.destroy();
            return null;
        }
        if (_log.shouldDebug()) {
            _log.debug("Encrypted NewSession: " + enc.length + " bytes " + state);
        }

        // overwrite eph. key with encoded key
        DHState eph = state.getLocalEphemeralKeyPair();
        if (eph == null || !eph.hasEncodedPublicKey()) {
            if (_log.shouldWarn())
                _log.warn("Bad NewSession state");
            state.destroy();
            return null;
        }

        eph.getEncodedPublicKey(enc, 0);
        if (_log.shouldDebug()) {
            _log.debug("Elligator2 encoded ephemeral key -> Key: " + Base64.encode(enc, 0, 32));
        }

        // tell the SKM
        keyManager.createSession(target, to, state, callback);
        return enc;
    }

    /**
     * <p>Scenario 1A: New Session Message from an anonymous source - the NS-N
     * shape of the class javadoc.
     *
     * @param cloves the cloves to encrypt and send
     * @param target the peer's static public key to encrypt to
     * @return the encrypted anonymous NewSession message, or null if the handshake fails
     * @since 0.9.49
     */
    private byte[] encryptNewSession(CloveSet cloves, PublicKey target) {
        HandshakeState state;
        try {
            state = new HandshakeState(NoiseInit.PatternID.N_NO_RESPONSE, HandshakeState.INITIATOR, _context.commSystem().getXDHFactory());
        } catch (GeneralSecurityException gse) {
            throw new IllegalStateException("Bad protocol", gse);
        }
        state.getRemotePublicKey().setPublicKey(target.getData(), 0);
        state.start();
        if (_log.shouldDebug())
            _log.debug("State before encrypt new session: " + state);

        byte[] payload = createPayload(cloves, cloves.getExpiration(), NS_N_OVERHEAD);

        byte[] enc = new byte[KEYLEN + payload.length + MACLEN];
        try {
            state.writeMessage(enc, 0, payload, 0, payload.length);
        } catch (GeneralSecurityException gse) {
            if (_log.shouldWarn())
                _log.warn("Encrypting Noise N handshake message failed -> Sending nothing" +
                          Log.errorWords(gse));
            state.destroy();
            return null;
        }
        if (_log.shouldDebug())
            _log.debug("Encrypted the Noise N handshake: " + enc.length + " bytes, state: " + state);

        state.destroy();
        return enc;
    }

    /**
     * <p>Scenario 2: New Session Reply Message - the NSR shape of the class
     * javadoc, whose handshake block is 56 bytes.
     *
     * @param cloves the cloves to encrypt and send
     * @param target the peer's static public key we are replying to
     * @param state must have already been cloned
     * @param currentTag the 8-byte session tag to prefix the message with, mixed
     *                   into the handshake hash
     * @param keyManager updated with the split keys and the callback on success
     * @param callback may be null
     * @return the encrypted NewSessionReply, or null if either part of the encrypt fails
     */
    private byte[] encryptNewSessionReply(CloveSet cloves, PublicKey target, HandshakeState state,
                                          RatchetSessionTag currentTag, RatchetSKM keyManager,
                                          ReplyCallback callback) {
        if (_log.shouldDebug())
            _log.debug("State before encrypting NewSessionReply: " + state);
        byte[] tag = currentTag.getData();
        state.mixHash(tag, 0, TAGLEN);
        if (_log.shouldDebug())
            _log.debug("State after MixHash tag before encrypting NewSessionReply: " + state);

        byte[] payload = createPayload(cloves, 0, NSR_OVERHEAD);

        // part 1 - tag and empty payload
        int enclen = TAGLEN + KEYLEN + MACLEN + payload.length + MACLEN;
        DHState hyb = state.getLocalHybridKeyPair();
        if (hyb != null) {
            enclen += hyb.getPublicKeyLength() + MACLEN;
        }
        byte[] enc = new byte[enclen];
        System.arraycopy(tag, 0, enc, 0, TAGLEN);
        try {
            state.writeMessage(enc, TAGLEN, ZEROLEN, 0, 0);
        } catch (GeneralSecurityException gse) {
            if (_log.shouldWarn())
                _log.warn("Encrypting part 1 of NewSessionReply failed -> Sending nothing" +
                          Log.errorWords(gse));
            return null;
        }
        if (_log.shouldDebug())
            _log.debug("Encrypted NewSessionReply: " + enc.length + " bytes " + state);

        // overwrite eph. key with encoded key
        DHState eph = state.getLocalEphemeralKeyPair();
        if (eph == null || !eph.hasEncodedPublicKey()) {
            if (_log.shouldWarn())
                _log.warn("Bad NewSessionReply state");
            return null;
        }
        eph.getEncodedPublicKey(enc, TAGLEN);

        // split()
        // Noise does it too but it trashes the keys
        SplitKeys split = new SplitKeys(state, _hkdf);
        CipherStatePair ckp = state.split();
        CipherState sender = ckp.getSender();
        byte[] hash = state.getHandshakeHash();

        // part 2 - payload
        byte[] encpayloadkey = new byte[32];
        _hkdf.calculate(split.k_ba.getData(), ZEROLEN, INFO_6, encpayloadkey);
        sender.initializeKey(encpayloadkey, 0);
        int off = TAGLEN + KEYLEN + MACLEN;
        if (hyb != null) {
            off += hyb.getPublicKeyLength() + MACLEN;
        }
        try {
            sender.encryptWithAd(hash, payload, 0, enc, off, payload.length);
        } catch (GeneralSecurityException gse) {
            if (_log.shouldWarn())
                _log.warn("Encrypting part 2 of NewSessionReply failed -> Sending nothing" +
                          Log.errorWords(gse));
            return null;
        }
        // tell the SKM
        keyManager.updateSession(target, null, state, callback, split);

        return enc;
    }

    /**
     * <p>Scenario 3: Existing Session Message - the ES shape of the class javadoc.
     *
     * @param cloves the cloves to encrypt and send
     * @param target only used if callback is non-null to register it
     * @param re the tag, key and pending next keys and acks taken from the key manager
     * @param callback may be null, if non-null an ack is requested and the callback
     *                 registered for this tag
     * @param keyManager registers the callback for this tag when callback is non-null
     * @return the encrypted ExistingSession message, or null if the AEAD encrypt fails
     */
    private byte[] encryptExistingSession(CloveSet cloves, PublicKey target, RatchetEntry re,
                                          ReplyCallback callback,
                                          RatchetSKM keyManager) {
        boolean ackreq = callback != null || ACKREQ_IN_ES;
        byte[] rawTag = re.tag.getData();
        byte[] payload = createPayload(cloves, 0, ackreq, re.nextForwardKey, re.nextReverseKey, re.acksToSend, ES_OVERHEAD);
        SessionKeyAndNonce key = re.key;
        int nonce = key.getNonce();
        byte[] encr = encryptAEADBlock(rawTag, payload, key, nonce);
        if (encr != null) {
            System.arraycopy(rawTag, 0, encr, 0, TAGLEN);
            if (callback != null)
                keyManager.registerCallback(target, re.keyID, nonce, callback);
        }
        return encr;
    }

    /**
     * <p>Create an Existing Session Message to an anonymous target
     * using the given session key and tag, for netdb DSM/DSRM replies.
     * Called from MessageWrapper.
     * <p>
     * No datetime, no next key, no acks, no ack requests.
     * n=0, ad = the 8-byte session tag, in the ES shape of the class javadoc.
     *
     * @param cloves the cloves to encrypt and send
     * @param key existing session key for the ES scheme
     * @param tag session tag to prefix the block with, naming the key to the receiver
     * @return encrypted data or null on failure
     * @since 0.9.46
     */
    public byte[] encrypt(CloveSet cloves, SessionKey key, RatchetSessionTag tag) {
        byte[] rawTag = tag.getData();
        byte[] payload = createPayload(cloves, 0, ES_OVERHEAD);
        byte[] encr = encryptAEADBlock(rawTag, payload, key, 0);
        if (encr != null) {
        System.arraycopy(rawTag, 0, encr, 0, TAGLEN);
        } else if (_log.shouldWarn()) {
            _log.warn("ECIES ExistingSession encryption failure");
        }
        return encr;
    }

    /**
     * <p>Encrypt the data to the target using the given key from an anonymous source,
     * for netdb lookups.
     * Called from MessageWrapper.
     *
     * @param cloves the cloves to encrypt and send
     * @param target public key to which the data should be encrypted.
     * @return encrypted data or null on failure
     * @since 0.9.48
     */
    public byte[] encrypt(CloveSet cloves, PublicKey target) {
        return encrypt(cloves, target, null, null, null, null);
    }

    /**
     * <p>Encrypt the data with the given key and nonce.
     *
     * @param ad may be null
     * @param data the payload to encrypt
     * @param key the 32-byte ChaCha20-Poly1305 session key
     * @param n the nonce for this message, 0 for the anonymous netdb replies
     * @return a buffer with room for the ad, then the ciphertext and the 16-byte
     *         MAC, or null if the cipher fails
     */
    private final byte[] encryptAEADBlock(byte[] ad, byte[] data, SessionKey key, long n) {
        ChaChaPolyCipherState chacha = _chachaLocal.get();
        chacha.initializeKey(key.getData(), 0);
        chacha.setNonce(n);
        int adsz = ad != null ? ad.length : 0;
        byte[] enc = new byte[adsz + data.length + MACLEN];
        try {
            chacha.encryptWithAd(ad, data, 0, enc, adsz, data.length);
        } catch (GeneralSecurityException e) {
            if (_log.shouldWarn())
                _log.warn("Encrypting AEAD block failed -> Sending nothing" + Log.errorWords(e));
            return null;
        } finally {
            chacha.destroy();
        }
        return enc;
    }

    /**
     * <p>Compute the Curve25519 Diffie-Hellman shared secret for the given key pair.
     *
     * @param privkey local ECIES_X25519 private key
     * @param pubkey remote ECIES_X25519 public key
     * @return the 32 byte shared secret wrapped as an ECIES_X25519 private key
     */
    static final PrivateKey doDH(PrivateKey privkey, PublicKey pubkey) {
        byte[] dh = new byte[KEYLEN];
        Curve25519.eval(dh, 0, privkey.getData(), pubkey.getData());
        return new PrivateKey(EncType.ECIES_X25519, dh);
    }

    /////////////////////////////////////////////////////////
    // payload stuff
    /////////////////////////////////////////////////////////

    /**
     * <p>Does this ratchet frame still have room for another next-key block?
     * <p>The spec allows two, one forward and one reverse. Each block kept here turns
     * into a pending inbound session, so a frame padded with more than two is buying
     * pending sessions without paying for them, and the excess is dropped rather than
     * installed.
     *
     * @param received the next-key blocks already collected for this frame
     * @return true if one more block may be kept
     * @since 0.9.72+
     */
    static boolean hasRoomForNextKey(int received) {
        return received < MAX_NEXT_KEYS;
    }

    private class PLCallback implements RatchetPayload.PayloadCallback {
        /** <p>Non-null, may be empty. */
        public final List<GarlicClove> cloveSet = new ArrayList<>(3);
        /** <p>The session key manager for the sender. */
        private final RatchetSKM skm;
        /** <p>The sender's ratchet public key. */
        private final PublicKey remote;
        /** <p>The datetime value. */
        public long datetime;
        /** <p>Null or non-empty. */
        public List<NextSessionKey> nextKeys;
        /** <p>Whether an ack was requested. */
        public boolean ackRequested;

        /**
         * <p>NS/NSR.
         */
        public PLCallback() {
            this(null, null);
        }

        /**
         * <p>Callback for an ES payload, which unlike NS/NSR may carry an ACK to hand
         * back to the ratchet session key manager.
         *
         * @param keyManager only for ES, otherwise null
         * @param remoteKey only for ES, otherwise null
         * @since 0.9.46
         */
        public PLCallback(RatchetSKM keyManager, PublicKey remoteKey) {
            skm = keyManager;
            remote = remoteKey;
        }
        /** <p>Process a datetime field from the payload. */

        public void gotDateTime(long time) throws DataFormatException {
            if (_log.shouldDebug())
                _log.debug("Received DATE block: " + DataHelper.formatTime(time));
            if (datetime != 0)
                throw new DataFormatException("Multiple DATETIME blocks");
            datetime = time;
            long now = _context.clock().now();
            if (time < now - MAX_NS_AGE ||
                time > now + MAX_NS_FUTURE) {
                // the skew, not the timestamp: the reader has no clock to subtract from,
                // and a date says nothing about how far the peer's clock sits from ours
                throw new DataFormatException("Excess clock skew in Inbound NewSession: " +
                        DataHelper.formatDuration(Math.abs(time - now)) +
                        (time < now ? " behind" : " ahead"));
            }
        }
        /**
         * <p>Process an options field from the payload.
         * <p>Intentionally a log-only no-op. This router never emits an OPTIONS
         * block (no option bytes are negotiated in {@code createPayload()}) and no
         * local state transition, tag, session key, or acknowledgement behavior is
         * defined in terms of OPTIONS, so ignoring a received block is
         * protocol-correct. The length and framing are already validated by the
         * parser.
         *
         * @param options the option bytes
         * @param isHandshake true only for message 3 part 2
         */
        public void gotOptions(byte[] options, boolean isHandshake) {
            if (_log.shouldDebug())
                _log.debug("Received OPTIONS block (" + options.length + " bytes)");
        }
        /** <p>Process a garlic clove field from the payload. */

        public void gotGarlic(GarlicClove clove) {
            if (_log.shouldDebug())
                _log.debug("Received GARLIC block: " + clove);
            cloveSet.add(clove);
        }
        /** <p>Process a next key field from the payload. */

        public void gotNextKey(NextSessionKey next) {
            if (_log.shouldDebug())
                _log.debug("Received NEXTKEY block" + next);
            // could have both a forward and reverse.
            // shouldn't have two forwards or two reverses
            if (nextKeys != null && !hasRoomForNextKey(nextKeys.size())) {
                if (_log.shouldWarn())
                    _log.warn("Ignoring an excess next key block -> The frame already carries two");
                return;
            }
            if (nextKeys == null)
                nextKeys = new ArrayList<>(MAX_NEXT_KEYS);
            nextKeys.add(next);
        }
        /** <p>Process an ack field from the payload. */

        public void gotAck(int id, int n) {
            if (_log.shouldDebug())
                _log.debug("Received ACK block: " + id + " / " + n);
            if (skm != null)
                skm.receivedACK(remote, id, n);
            else if (_log.shouldWarn())
                _log.warn("ACK received during NewSession or NewSessionReply -> Ignored");
        }
        /** <p>Process an ack request field from the payload. */

        public void gotAckRequest() {
            if (_log.shouldDebug())
                _log.debug("Received ACK REQUEST block");
            ackRequested = true;
        }
        /**
         * <p>Process a termination field from the payload.
         * <p>Intentionally a log-only no-op. Ratchet sessions here end by
         * ratchet key rotation or by the session expiring in
         * {@code RatchetSKM.aggressiveExpire()}, never by a peer-sent
         * TERMINATION block, and this router never emits one. The parser
         * already rejects any block following a TERMINATION other than
         * padding, so the framing is enforced without acting on the reason.
         *
         * @param reason the peer's termination reason code, 0-255
         */
        public void gotTermination(int reason) {
            if (_log.shouldDebug())
                _log.debug("Received TERMINATION block, reason: " + reason);
        }
        /**
         * <p>Process a PN field from the payload.
         * <p>Intentionally a log-only no-op. The message number block is an
         * optional advisory hint for out-of-order reassembly; ratchet
         * decryption here is authenticated per message and does not dedupe by
         * number, and this router never emits a PN block. Accepting and
         * ignoring it is therefore protocol-correct.
         *
         * @param pn the peer's message number, 0-65535
         */
        public void gotPN(int pn) {
            if (_log.shouldDebug())
                _log.debug("Received PN block, pn: " + pn);
        }
        /** <p>Process an unknown field from the payload. */

        public void gotUnknown(int type, int len) {
            if (_log.shouldDebug())
                _log.debug("Received UNKNOWN block, type: " + type + " len: " + len);
        }
        /** <p>Process a padding field from the payload. */

        public void gotPadding(int paddingLength, int frameLength) {
            if (_log.shouldDebug())
                _log.debug("Received PADDING block, len: " + paddingLength + " in frame len: " + frameLength);
        }
    }

    /**
     * <p>Create the payload, adding a DateTime block if expiration is greater than zero.
     *
     * @param cloves the garlic cloves to include as payload blocks
     * @param expiration if greater than zero, add a DateTime block
     * @param overhead bytes to be added later, to assist in padding calculation
     * @return the padded payload blocks, ready for the handshake or AEAD layer
     * @since 0.9.46
     */
    private byte[] createPayload(CloveSet cloves, long expiration, int overhead) {
        return createPayload(cloves, expiration, false, null, null, null, overhead);
    }

    /** <p>First size bucket for the padding distribution. */
    private static final int B1 = 944;
    /** <p>Second size bucket for the padding distribution. */
    private static final int B2 = 1936;
    /** <p>Third size bucket for the padding distribution. */
    private static final int B3 = 2932;

    /**
     * <p>Create the payload from the given cloves and optional blocks.
     *
     * @param cloves the garlic cloves to include as payload blocks
     * @param expiration if greater than zero, add a DateTime block
     * @param ackreq to request an ack, must be false for NS/NSR
     * @param nextKey1 next session key block to include, may be null
     * @param nextKey2 second next session key block, may be null
     * @param acksToSend acknowledgement ids to send, may be null
     * @param overhead bytes to be added later, to assist in padding calculation
     * @return the payload blocks, padded to stay under the tunnel message size
     *         boundaries of 944, 1936 or 2932 bytes
     */
    private byte[] createPayload(CloveSet cloves, long expiration,
                                 boolean ackreq, NextSessionKey nextKey1,
                                 NextSessionKey nextKey2, List<Integer> acksToSend,
                                 int overhead) {
        int count = cloves.getCloveCount();
        int len = 0;
        BlockPool pool = _blockPool.get();
        List<Block> blocks = pool.getBlocks();
        if (expiration > 0) {
            Block block = pool.acquireDateTime(expiration);
            blocks.add(block);
            len += block.getTotalLength();
        }
        if (nextKey1 != null) {
            Block block = pool.acquireNextKey(nextKey1);
            blocks.add(block);
            len += block.getTotalLength();
        }
        if (nextKey2 != null) {
            Block block = pool.acquireNextKey(nextKey2);
            blocks.add(block);
            len += block.getTotalLength();
        }
        for (int i = 0; i < count; i++) {
            GarlicClove clove = cloves.getClove(i);
            Block block = pool.acquireClove(clove);
            blocks.add(block);
            len += block.getTotalLength();
        }
        if (ackreq) {
            // put after the cloves so recipient has any LS garlic
            Block block = pool.acquireAckReq();
            blocks.add(block);
            len += block.getTotalLength();
        }
        if (acksToSend != null) {
            Block block = pool.acquireAck(acksToSend);
            blocks.add(block);
            len += block.getTotalLength();
        }

        // Padding
        // Key lengths we're trying to not exceed:
        // 944 for one tunnel message
        // 1936 for two tunnel messages
        // 2932 for three tunnel messages
        // See streaming ConnectionOptions for the math
        int fixedpad;
        int randompad;
        int totlen = len + overhead;
        if ((totlen > B1 - BHLEN && totlen <= B1) ||
            (totlen > B2 - BHLEN && totlen <= B2) ||
            (totlen > B3 - BHLEN && totlen <= B3)) {
            // no room for block
            fixedpad = 0;
            randompad = 0;
        } else if (totlen > B1 - BHLEN - MAXPAD && totlen <= B1 - BHLEN) {
            // fill it up
            fixedpad = B1 - BHLEN - totlen;
            randompad = 0;
        } else if (totlen > B2 - BHLEN - MAXPAD && totlen <= B2 - BHLEN) {
            // fill it up
            fixedpad = B2 - BHLEN - totlen;
            randompad = 0;
        } else if (totlen > B3 - BHLEN - MAXPAD && totlen <= B3 - BHLEN) {
            // fill it up
            fixedpad = B3 - BHLEN - totlen;
            randompad = 0;
        } else {
            // we're not close to a boundary, just do random
            fixedpad = 0;
            randompad = MAXPAD;
        }
        if (fixedpad > 0 || randompad > 0) {
            int padlen;
            if (fixedpad > 0) {
                padlen = fixedpad;
            } else {
                padlen = _context.random().nextInt(randompad);
                if (overhead == NS_OVERHEAD &&
                    ((totlen + BHLEN + padlen) & 0x0f) == 2) {
                    // do a favor for muxed decrypt
                    if (padlen > 0)
                        padlen--;
                    else
                        padlen++;
                }
            }
            // zeros
            Block block = pool.acquirePadding(padlen);
            blocks.add(block);
            len += block.getTotalLength();
        }
        byte[] payload = new byte[len];
        int payloadlen = RatchetPayload.writePayload(payload, 0, blocks);
        if (payloadlen != len)
            throw new IllegalStateException("Payload size mismatch");
        pool.release(blocks);
        return payload;
    }

    /**
     * <p>Schedules the delayed reply to an NS message.
     *
     * @param from the sender's ratchet key
     * @param cloveSet the decrypted cloves to reply with
     * @param skm the session key manager for the sender
     */
    private void setResponseTimerNS(PublicKey from, List<GarlicClove> cloveSet, RatchetSKM skm) {
        Destination us = skm.getDestination();
        // temp for router SKM
        if (us == null)
            return;
        for (GarlicClove clove : cloveSet) {
            I2NPMessage msg = clove.getData();
            if (msg.getType() != DatabaseStoreMessage.MESSAGE_TYPE)
                continue;
            DatabaseStoreMessage dsm = (DatabaseStoreMessage) msg;
            DatabaseEntry entry = dsm.getEntry();
            if (entry.getType() != DatabaseEntry.KEY_TYPE_LS2)
                continue;
            LeaseSet2 ls2 = (LeaseSet2) entry;
            // i2pd bug?
            if (ls2.getLeaseCount() == 0)
                return;
            if (!ls2.isCurrent(Router.LEASE_FUDGE_FACTOR))
                continue;
            PublicKey pk = ls2.getEncryptionKey(getEncTypeSet(from.getType()));
            if (!from.equals(pk))
                continue;
            if (!ls2.verifySignature())
                continue;
            // OK, we have a valid place to send the reply
            Destination d = ls2.getDestination();
            if (_log.shouldInfo())
                _log.info("Validated NewSession sender: [" + d.calculateHash().toShortBase32() + "]");
            ACKTimer ack = new ACKTimer(_context, us, d);
            if (skm.registerTimer(from, d, ack)) {
                ack.schedule(1000);
            }
            return;
        }
        if (_log.shouldInfo())
            _log.info("Unvalidated NewSession sender: " + from);
    }

    /**
     * <p>Schedules the delayed reply to an NSR message.
     *
     * @param from the sender's ratchet key
     * @param cloveSet the decrypted cloves to reply with
     * @param skm the session key manager for the sender
     */
    private void setResponseTimer(PublicKey from, List<GarlicClove> cloveSet, RatchetSKM skm) {
        Destination d = skm.getDestination(from);
        if (d != null) {
            Destination us = skm.getDestination();
            // temp for router SKM
            if (us == null)
                return;
            ACKTimer ack = new ACKTimer(_context, us, d);
            if (skm.registerTimer(from, null, ack)) {
                ack.schedule(1000);
            }
        } else {
            // we didn't get a LS in the original NS, but maybe we have one now
            if (_log.shouldInfo())
                _log.info("No full dest to ACK to, looking for LeaseSet from: " + from);
            setResponseTimerNS(from, cloveSet, skm);
        }
    }

    /**
     * <p>Per-thread pool of payload block objects and the block list,
     * to avoid allocation per outbound payload.
     *
     * @since 0.9.71+
     */
    static class BlockPool {

        /**
         * <p>Constructs an empty pool. Every list is initialised inline, so a bare
         * instance is immediately usable by the acquire methods.
         *
         * @since 0.9.71+
         */
        BlockPool() {}

        /** <p>Blocks taken from the pool, returned on release. */
        private final List<Block> blocks = new ArrayList<>(8);
        /** <p>Pooled garlic blocks. */
        private final List<GarlicBlock> cloveBlocks = new ArrayList<>(4);
        /** <p>Pooled padding blocks. */
        private final List<PaddingBlock> paddingBlocks = new ArrayList<>(2);
        /** <p>Pooled datetime blocks. */
        private final List<DateTimeBlock> datetimeBlocks = new ArrayList<>(1);
        /** <p>Pooled next-key blocks. */
        private final List<NextKeyBlock> nextKeyBlocks = new ArrayList<>(1);
        /** <p>Pooled ack blocks. */
        private final List<AckBlock> ackBlocks = new ArrayList<>(1);
        /** <p>Pooled ack-request blocks. */
        private final List<AckRequestBlock> ackReqBlocks = new ArrayList<>(1);

        /**
         * <p>The reusable block list, already cleared.
         *
         * @return the empty mutable list the caller fills with this payload's blocks
         */
        List<Block> getBlocks() {
            blocks.clear();
            return blocks;
        }

        /**
         * <p>Take a pooled GarlicBlock for this clove, or allocate one.
         *
         * @param clove the clove to wrap, borrowed for the payload's lifetime
         * @return a GarlicBlock holding clove, ready to be serialized
         */
        GarlicBlock acquireClove(GarlicClove clove) {
            if (cloveBlocks.isEmpty())
                return new GarlicBlock(clove);
            GarlicBlock b = cloveBlocks.remove(cloveBlocks.size() - 1);
            b.setClove(clove);
            return b;
        }

        /**
         * <p>Take a pooled PaddingBlock of this size, or allocate one.
         *
         * @param size the padding length in bytes, 0 or more
         * @return a PaddingBlock writing that many zero bytes
         */
        PaddingBlock acquirePadding(int size) {
            if (paddingBlocks.isEmpty())
                return new PaddingBlock(size);
            PaddingBlock b = paddingBlocks.remove(paddingBlocks.size() - 1);
            b.setSize(size);
            return b;
        }

        /**
         * <p>Take a pooled DateTimeBlock for this expiry, or allocate one.
         *
         * @param time the expiry in ms since the epoch (4-byte seconds on the wire)
         * @return a DateTimeBlock carrying time
         */
        DateTimeBlock acquireDateTime(long time) {
            if (datetimeBlocks.isEmpty())
                return new DateTimeBlock(time);
            DateTimeBlock b = datetimeBlocks.remove(datetimeBlocks.size() - 1);
            b.setTime(time);
            return b;
        }

        /**
         * <p>Take a pooled NextKeyBlock for this key, or allocate one.
         *
         * @param nextKey the next ratchet key to hand to the recipient
         * @return a NextKeyBlock carrying nextKey
         */
        NextKeyBlock acquireNextKey(NextSessionKey nextKey) {
            if (nextKeyBlocks.isEmpty())
                return new NextKeyBlock(nextKey);
            NextKeyBlock b = nextKeyBlocks.remove(nextKeyBlocks.size() - 1);
            b.setNext(nextKey);
            return b;
        }

        /**
         * <p>Take a pooled AckBlock for these acknowledgements, or allocate one.
         *
         * @param acks the packed acks, each id &lt;&lt; 16 | n, for the messages being acknowledged
         * @return an AckBlock listing acks, in the order given
         */
        AckBlock acquireAck(List<Integer> acks) {
            if (ackBlocks.isEmpty())
                return new AckBlock(acks);
            AckBlock b = ackBlocks.remove(ackBlocks.size() - 1);
            b.setAcks(acks);
            return b;
        }

        /**
         * <p>Take a pooled AckRequestBlock, or allocate one.
         *
         * @return an empty AckRequestBlock, asking the recipient to acknowledge
         */
        AckRequestBlock acquireAckReq() {
            if (ackReqBlocks.isEmpty())
                return new AckRequestBlock();
            return ackReqBlocks.remove(ackReqBlocks.size() - 1);
        }

        /**
         * <p>Return all blocks to their pools and clear the list.
         * <p>
         * A pooled block is handed back with whatever it last carried still
         * reachable from it, so the reference-holding types are cleared on the
         * way in: a GarlicBlock pins the whole clove and everything the clove
         * holds, and a NextKeyBlock pins a live session key. The pools are
         * per-thread, so an uncleared block keeps that object for the life of
         * the transport thread. Every acquire re-arms the field before the block
         * is returned to the caller, so a cleared block is never read.
         *
         * @param blocks the block list to recycle, emptied by this call
         */
        void release(List<Block> blocks) {
            for (Block b : blocks) {
                if (b instanceof GarlicBlock) {
                    GarlicBlock gb = (GarlicBlock) b;
                    gb.setClove(null);
                    cloveBlocks.add(gb);
                } else if (b instanceof PaddingBlock) {
                    paddingBlocks.add((PaddingBlock) b);
                } else if (b instanceof DateTimeBlock) {
                    datetimeBlocks.add((DateTimeBlock) b);
                } else if (b instanceof NextKeyBlock) {
                    NextKeyBlock nb = (NextKeyBlock) b;
                    nb.setNext(null);
                    nextKeyBlocks.add(nb);
                } else if (b instanceof AckBlock) {
                    ackBlocks.add((AckBlock) b);
                } else if (b instanceof AckRequestBlock) {
                    ackReqBlocks.add((AckRequestBlock) b);
                }
            }
            blocks.clear();
        }
    }

    /** <p>Per-thread pool of ratchet payload blocks. */
    private static final ThreadLocal<BlockPool> _blockPool = new ThreadLocal<BlockPool>() {
        @Override
        protected BlockPool initialValue() {
            return new BlockPool();
        }
    };

}

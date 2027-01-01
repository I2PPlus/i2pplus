package net.i2p.data;

import net.i2p.I2PAppContext;
import net.i2p.crypto.Blinding;
import net.i2p.crypto.ChaCha20;
import net.i2p.crypto.DSAEngine;
import net.i2p.crypto.EncType;
import net.i2p.crypto.HKDF;
import net.i2p.crypto.KeyPair;
import net.i2p.crypto.SHA256Generator;
import net.i2p.crypto.SigType;
import net.i2p.crypto.x25519.X25519DH;
import net.i2p.util.ByteArrayStream;
import net.i2p.util.Clock;
import net.i2p.util.Log;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * <p>Implementation of EncryptedLeaseSet as specified in
 * <a href="https://i2p.net/en/proposals/123-new-netdb-entries/">Proposal 123: New NetDb Entries</a>.
 * <p>EncryptedLeaseSet provides privacy and authentication enhancements over standard LeaseSet2:</p>
 * <ul>
 * <li>LeaseSet content is encrypted using authenticated encryption</li>
 * <li>Supports per-client and group-based access control</li>
 * <li>Uses blinded keys for enhanced privacy</li>
 * <li>Requires authentication data for decryption</li>
 * <li>Protects tunnel endpoints from unauthorized discovery</li>
 * </ul>
 * <p><strong>Key Features:</strong></p>
 * <ul>
 * <li><strong>Authentication Types:</strong> Supports DH, PSK, and no authentication</li>
 * <li><strong>Blinded Keys:</strong> Uses {@link #getSigningKey} for the blinded key (revocation key in super)</li>
 * <li><strong>Encryption:</strong> Content encrypted with {@link ChaCha20}-Poly1305 AEAD</li>
 * <li><strong>Access Control:</strong> Fine-grained control over who can decrypt the LeaseSet</li>
 * </ul>
 * <p><strong>Usage:</strong></p>
 * <ul>
 * <li>Services requiring restricted access to tunnel endpoints</li>
 * <li>Private services with authenticated client access</li>
 * <li>Situations where tunnel endpoint discovery must be controlled</li>
 * </ul>
 * <p><strong>Authentication Methods:</strong></p>
 * <ul>
 * <li>{@link BlindData#AUTH_NONE} - No authentication required</li>
 * <li>{@link BlindData#AUTH_DH} - Diffie-Hellman key exchange authentication</li>
 * <li>{@link BlindData#AUTH_PSK} - Pre-shared key authentication</li>
 * </ul>
 * <p><strong>Implementation Status:</strong> PRELIMINARY - Subject to change as the proposal evolves.</p>
 *
 * @since 0.9.38
 */
public class EncryptedLeaseSet extends LeaseSet2 {

    /** <p>Includes salt. */
    private byte[] _encryptedData;
    /** <p>Decrypted LeaseSet 2 instance. */
    private LeaseSet2 _decryptedLS2;
    /** <p>Cached calculated hash value. */
    private Hash __calculatedHash;
    /** <p>Alpha signing private key. */
    private SigningPrivateKey _alpha;
    /** <p>To decrypt with if we don't have the full destination. */
    private SigningPublicKey _unblindedSPK;
    /** <p>Secret passphrase for decryption. */
    private String _secret;
    /** <p>Client private key for decryption. */
    private PrivateKey _clientPrivateKey;
    /** <p>Logger instance. */
    private final Log _log;
    /** <p>Authorization type of this lease set. */
    private int _authType;
    /** <p>Number of keys in the encrypted set. */
    private int _numKeys;

    /** <p>Minimum encrypted data size (salt + IV). */
    private static final int MIN_ENCRYPTED_SIZE = 8 + 16;
    /** <p>Maximum encrypted data size. */
    private static final int MAX_ENCRYPTED_SIZE = 4096;

    /** <p>Salt length in bytes. */
    private static final int SALT_LEN = 32;
    /** <p>Credential ASCII bytes. */
    private static final byte[] CREDENTIAL = DataHelper.getASCII("credential");
    /** <p>Subcredential ASCII bytes. */
    private static final byte[] SUBCREDENTIAL = DataHelper.getASCII("subcredential");
    /** <p>ELS2 level 1 key label. */
    private static final String ELS2L1K = "ELS2_L1K";
    /** <p>ELS2 level 2 key label. */
    private static final String ELS2L2K = "ELS2_L2K";
    /** <p>ELS2 Diffie-Hellman key label. */
    private static final String ELS2_DH = "ELS2_XCA";
    /** <p>ELS2 pre-shared key label. */
    private static final String ELS2_PSK = "ELS2PSKA";
    /** <p>AES-GCM initialization vector length. */
    private static final int IV_LEN = 12;
    /** <p>Client identifier length in bytes. */
    private static final int ID_LEN = 8;
    /** <p>Cookie length in bytes. */
    private static final int COOKIE_LEN = 32;
    /** <p>Combined client ID and cookie length. */
    private static final int CLIENT_LEN = ID_LEN + COOKIE_LEN;

    /**
     * <p>Cached HKDF for layer encryption/decryption. HKDF is stateless (it only
     * holds the context, and the context's HMAC256Generator is itself
     * thread-safe), so one instance per context is reusable by all client
     * threads and saves an allocation per encrypt/decrypt.
     */
    private static volatile HKDF _hkdf;
    /** <p>The context {@link #_hkdf} was built for, so a context change forces a rebuild. */
    private static volatile I2PAppContext _hkdfCtx;

    /**
     * <p>Get the shared HKDF for a context.
     * The cached instance is rebuilt if the context differs, so a context swap
     * never leaves a HKDF bound to a stale one. A racy double build is
     * harmless, as both instances are equivalent.
     *
     * @param ctx the app context
     * @return the shared HKDF, never null
     */
    private static HKDF hkdf(I2PAppContext ctx) {
        if (_hkdfCtx != ctx) {
            synchronized (EncryptedLeaseSet.class) {
                if (_hkdfCtx != ctx) {
                    _hkdf = new HKDF(ctx);
                    _hkdfCtx = ctx;
                }
            }
        }
        return _hkdf;
    }

    /**
     * <p>Creates a new EncryptedLeaseSet with default values.
     */
    public EncryptedLeaseSet() {
        super();
        _log = I2PAppContext.getGlobalContext().logManager().getLog(EncryptedLeaseSet.class);
    }

    /**
     * <p>Leaseset or null if not decrypted.
     * @return leaseset or null if not decrypted.
     * @since 0.9.39
     */
    public LeaseSet2 getDecryptedLeaseSet() {
        return _decryptedLS2;
    }

    /**
     * <p>Must be set before sign or verify.
     * Must be called before {@link #setDestination} or setSigningKey(), or alpha will be wrong.
     *
     * @param secret null or "" for none (default)
     * @since 0.9.39
     */
    public void setSecret(String secret) {
        if (_signingKey != null && !DataHelper.eq(secret, _secret) && _log.shouldWarn()) {
            _log.warn("Setting LeaseSet secret after signing key -> Read key alpha will be wrong");
        }
        _secret = secret;
    }

    /**
     * <p>Must be set before verify for per-client auth.
     *
     * @param privKey non-null
     * @since 0.9.41
     */
    public void setClientPrivateKey(PrivateKey privKey) {
        _clientPrivateKey = privKey;
    }

    ///// overrides below here

    /**
     * <p>Entry type for the network database.
     *
     * @return KEY_TYPE_ENCRYPTED_LS2 or KEY_TYPE_LS2
     */
    @Override
    public int getType() {
        return (_signature != null) ? KEY_TYPE_ENCRYPTED_LS2 : KEY_TYPE_LS2;
    }

    /**
     * <p>0-16, or 0 if not decrypted.
     * @return 0-16, or 0 if not decrypted.
     */
    @Override
    public int getLeaseCount() {
        return _decryptedLS2 != null ? _decryptedLS2.getLeaseCount() : 0;
    }

    /**
     * <p>Null if not decrypted.
     * @return null if not decrypted.
     */
    @Override
    public Lease getLease(int index) {
        return _decryptedLS2 != null ? _decryptedLS2.getLease(index) : null;
    }

    /**
     * <p>Null if not decrypted.
     * @return null if not decrypted.
     * @since 0.9.39
     */
    @Override
    public List<PublicKey> getEncryptionKeys() {
        if (_decryptedLS2 != null) return _decryptedLS2.getEncryptionKeys();
        return super.getEncryptionKeys();
    }

    /**
     * <p>If more than one key, return the first supported one.
     * If none supported, return null.
     *
     * @return first supported key or null
     * @since 0.9.44
     */
    @Override
    public PublicKey getEncryptionKey(Set<EncType> supported) {
        if (_decryptedLS2 != null) return _decryptedLS2.getEncryptionKey(supported);
        return super.getEncryptionKey(supported);
    }

    /**
     * <p>Overridden to set the blinded key.
     * {@link #setSecret} MUST be called before this for non-null secret, or alpha will be wrong.
     *
     * @param dest non-null, must be EdDSA_SHA512_Ed25519 or RedDSA_SHA512_Ed25519
     * @throws IllegalStateException if already signed
     * @throws IllegalArgumentException if not EdDSA
     */
    @Override
    public void setDestination(Destination dest) {
        if (_signature != null && _destination != null) {
            if (!dest.equals(_destination)) throw new IllegalStateException();
        } else {
            _destination = dest;
        }
        SigningPublicKey spk = dest.getSigningPublicKey();
        setSigningKey(spk);
    }

    /**
     * <p>Overridden to set the blinded key.
     * setSecret() MUST be called before this for non-null secret, or alpha will be wrong.
     *
     * @param spk unblinded key non-null, must be EdDSA_SHA512_Ed25519 or RedDSA_SHA512_Ed25519
     * @throws IllegalStateException if already signed
     * @throws IllegalArgumentException if not EdDSA
     * @since 0.9.40
     */
    @Override
    public void setSigningKey(SigningPublicKey spk) {
        SigType type = spk.getType();
        if (type != SigType.EdDSA_SHA512_Ed25519 && type != SigType.RedDSA_SHA512_Ed25519) throw new IllegalArgumentException();
        if (_unblindedSPK != null) {
            if (!_unblindedSPK.equals(spk)) throw new IllegalArgumentException("Unblinded pubkey mismatch");
        } else {
            _unblindedSPK = spk;
        }
        SigningPublicKey bpk = blind(spk);
        if (_signingKey == null) _signingKey = bpk;
        else if (!_signingKey.equals(bpk)) throw new IllegalArgumentException("Blinded pubkey mismatch:" + "\nas received:   " + _signingKey + "\nas calculated: " + bpk);
    }

    /**
     * <p>Generate blinded pubkey from the unblinded pubkey in the destination,
     * which must have been previously set.
     *
     * @param spk the unblinded signing public key from the destination
     * @return the blinded public key
     * @since 0.9.39
     */
    private SigningPublicKey blind(SigningPublicKey spk) {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        if (_published <= 0) _alpha = Blinding.generateAlpha(ctx, spk, _secret);
        else _alpha = Blinding.generateAlpha(ctx, spk, _secret, _published);
        SigningPublicKey rv = Blinding.blind(spk, _alpha);
        if (_log.shouldDebug()) {
            _log.debug("Blinding the LeaseSet's signing key -> Original: " + spk +
                       " * Secret: " + Log.bounded(_secret, 12) +
                       "\n* Alpha: " + _alpha + " * Blinded: " + rv);
        }
        return rv;
    }

    /**
     * <p>Overridden to return the blinded key so super.{@link #verifySignature()} will work.
     *
     * @return SPK or null
     */
    @Override
    protected SigningPublicKey getSigningPublicKey() {
        return _signingKey;
    }

    /**
     * <p>This does NOT validate the signature.
     *
     * @throws IllegalStateException if called more than once or Destination already set
     */
    @Override
    public void readBytes(InputStream in) throws DataFormatException, IOException {
        if (_signingKey != null) throw new IllegalStateException();
        // LS2 header
        readHeader(in);
        // Encrypted LS2 part
        int encryptedSize = (int) DataHelper.readLong(in, 2);
        if (encryptedSize < MIN_ENCRYPTED_SIZE || encryptedSize > MAX_ENCRYPTED_SIZE) throw new DataFormatException("BAD LeaseSet size: " + encryptedSize);
        _encryptedData = new byte[encryptedSize];
        DataHelper.read(in, _encryptedData);
        // signature type depends on offline or not
        SigType type = isOffline() ? _transientSigningPublicKey.getType() : _signingKey.getType();
        _signature = new Signature(type);
        _signature.readBytes(in);
    }

    /**
     * <p>Before {@link #encrypt} is called, the inner leaseset.
     * After encrypt() is called, the encrypted data.
     * Without sig. This does NOT validate the signature.
     */
    @Override
    protected void writeBytesWithoutSig(OutputStream out) throws DataFormatException, IOException {
        if (_signingKey == null) throw new DataFormatException("Not enough data to write out a LeaseSet");
        if (_encryptedData == null) {
            super.writeHeader(out);
            writeBody(out);
        } else {
            // for signing the inner part
            writeHeader(out);
            // After signing
            // Encrypted LS2 part
            DataHelper.writeLong(out, 2, _encryptedData.length);
            out.write(_encryptedData);
        }
    }

    /**
     * <p>Overridden because we have a blinded key, not a dest.
     */
    @Override
    public boolean verifyOfflineSignature() {
        return verifyOfflineSignature(_signingKey);
    }

    /**
     * <p>Overridden because we have a blinded key, not a dest.
     */
    @Override
    protected void readHeader(InputStream in) throws DataFormatException, IOException {
        int stype = (int) DataHelper.readLong(in, 2);
        SigType type = SigType.getByCode(stype);
        if (type == null) throw new DataFormatException("Unknown key type " + stype);
        _signingKey = new SigningPublicKey(type);
        _signingKey.readBytes(in);
        _published = DataHelper.readLong(in, 4) * 1000;
        _expires = _published + (DataHelper.readLong(in, 2) * 1000);
        _flags = (int) DataHelper.readLong(in, 2);
        if (isOffline()) readOfflineBytes(in);
    }

    /**
     * <p>Overridden because we have a blinded key, not a dest.
     */
    @Override
    protected void writeHeader(OutputStream out) throws DataFormatException, IOException {
        DataHelper.writeLong(out, 2, _signingKey.getType().getCode());
        _signingKey.writeBytes(out);
        if (_published <= 0) setPublished(Clock.getInstance().now());
        DataHelper.writeLong(out, 4, _published / 1000);
        DataHelper.writeLong(out, 2, (_expires - _published) / 1000);
        DataHelper.writeLong(out, 2, _flags);
        if (isOffline()) writeOfflineBytes(out);
    }

    /**
     * <p>Overridden because we have a blinded key, not a dest.
     */
    @Override
    protected void readOfflineBytes(InputStream in) throws DataFormatException, IOException {
        _transientExpires = DataHelper.readLong(in, 4) * 1000;
        int itype = (int) DataHelper.readLong(in, 2);
        SigType type = SigType.getByCode(itype);
        if (type == null) throw new DataFormatException("Unknown signature type " + itype);
        _transientSigningPublicKey = new SigningPublicKey(type);
        _transientSigningPublicKey.readBytes(in);
        SigType stype = _signingKey.getType();
        _offlineSignature = new Signature(stype);
        _offlineSignature.readBytes(in);
    }

    /**
     * <p>Overridden because we have a blinded key, not a dest.
     */
    @Override
    protected void writeOfflineBytes(OutputStream out) throws DataFormatException, IOException {
        if (_transientSigningPublicKey == null || _offlineSignature == null) throw new DataFormatException("No offline key/sig");
        DataHelper.writeLong(out, 4, _transientExpires / 1000);
        DataHelper.writeLong(out, 2, _signingKey.getType().getCode());
        _transientSigningPublicKey.writeBytes(out);
        _offlineSignature.writeBytes(out);
    }

    /**
     * <p>Number of bytes, NOT including signature.
     */
    @Override
    public int size() {
        int rv = _signingKey.length() + 12;
        if (_encryptedData != null) rv += _encryptedData.length;
        else rv += 99; // TODO
        if (isOffline()) rv += 6 + _transientSigningPublicKey.length() + _offlineSignature.length();
        return rv;
    }

    /**
     * <p>This must be used instead of getDestination().{@link #getHash()}.
     * <p>
     * Overridden because we have a blinded key, not a dest.
     * This is the hash of the signing public key type and the signing public key.
     * Throws IllegalStateException if not initialized.
     *
     * @return the hash of the signing public key's type and key, not the destination hash
     * @throws IllegalStateException if the signing key is not set
     */
    @Override
    public Hash getHash() {
        if (__calculatedHash == null) {
            if (_signingKey == null) throw new IllegalStateException();
            int len = _signingKey.length();
            byte[] b = new byte[2 + len];
            DataHelper.toLong(b, 0, 2, _signingKey.getType().getCode());
            System.arraycopy(_signingKey.getData(), 0, b, 2, len);
            __calculatedHash = SHA256Generator.getInstance().calculateHash(b);
        }
        return __calculatedHash;
    }

    /**
     * <p>Throws IllegalStateException if not initialized.
     *
     * @param skey unused in this implementation
     * @throws IllegalStateException if the lease set is already encrypted or not signed
     */
    @Override
    public void encrypt(SessionKey skey) {
        encrypt(BlindData.AUTH_NONE, null);
    }

    /**
     * <p>Throws IllegalStateException if not initialized.
     * Ref: proposal 123.
     *
     * @param authType 0, 1, or 3, see {@link BlindData}
     * @param clientKeys The client's X25519 public or private keys, null if unused
     * @throws IllegalStateException if already encrypted, not signed, or the inner
     * layer cannot be written
     */
    public void encrypt(int authType, List<? extends SimpleDataStructure> clientKeys) {
        if (_encryptedData != null) throw new IllegalStateException("already encrypted");
        if (_signature == null) throw new IllegalStateException("not signed");
        ByteArrayOutputStream baos = new ByteArrayOutputStream(512);
        try {
            // Inner layer - type - data covered by sig
            baos.write(KEY_TYPE_LS2);
            super.writeHeader(baos);
            writeBody(baos);
            _signature.writeBytes(baos);
        } catch (DataFormatException dfe) {
            throw new IllegalStateException("Error encrypting LS2", dfe);
        } catch (IOException ioe) {
            throw new IllegalStateException("Error encrypting LS2", ioe);
        }

        // layer 2 (inner) encryption
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        byte[] salt = new byte[SALT_LEN];
        ctx.random().nextBytes(salt);
        HKDF hkdf = hkdf(ctx);
        byte[] key = new byte[32];
        // use first 12 bytes only
        byte[] iv = new byte[32];
        int authLen;
        _authType = authType; // debug
        if (authType == BlindData.AUTH_NONE) {
            authLen = 1;
        } else if (authType == BlindData.AUTH_DH || authType == BlindData.AUTH_PSK) {
            if (clientKeys == null || clientKeys.isEmpty()) throw new IllegalArgumentException("No client keys provided");
            _numKeys = clientKeys.size(); // debug
            authLen = 1 + SALT_LEN + 2 + (clientKeys.size() * CLIENT_LEN);
        } else {
            throw new IllegalArgumentException("BAD auth type " + authType);
        }
        byte[] authInput;
        byte[] authcookie = null;
        if (authType == BlindData.AUTH_NONE) {
            authInput = getHKDFInput(ctx);
        } else {
            authcookie = new byte[32];
            ctx.random().nextBytes(authcookie);
            if (_log.shouldDebug()) {
                _log.debug("Auth Cookie:\n* " + net.i2p.util.HexDump.dump(authcookie));
            }
            authInput = getHKDFInput(ctx, authcookie);
        }
        if (_log.shouldDebug()) {
            _log.debug("Deriving the inner layer key -> Inner HKDF salt:\n* " +
                       net.i2p.util.HexDump.dump(salt) +
                       "* Inner HKDF input:\n* " + net.i2p.util.HexDump.dump(authInput));
        }
        hkdf.calculate(salt, authInput, ELS2L2K, key, iv, 0);
        byte[] plaintext = baos.toByteArray();
        byte[] ciphertext = new byte[authLen + SALT_LEN + plaintext.length];

        // Middle layer
        if (authType == BlindData.AUTH_NONE) {
            // Flag only
            ciphertext[0] = BlindData.AUTH_NONE;
        } else {
            // Flag
            ciphertext[0] = (byte) (authType & 0x0f);
            if (clientKeys.size() > 1) Collections.shuffle(clientKeys);
            if (authType == BlindData.AUTH_DH) {
                // DH
                KeyPair encKeys = ctx.keyGenerator().generatePKIKeys(EncType.ECIES_X25519);
                PrivateKey esk = encKeys.getPrivate();
                PublicKey epk = encKeys.getPublic();
                // HKDF input is 100 bytes
                byte[] clientAuthInput = new byte[32 + authInput.length];
                // we copy over end of authInput from above
                // subcredential and timestamp remain unchanged
                System.arraycopy(authInput, 32, clientAuthInput, 64, 36);
                // pubkey
                System.arraycopy(epk.getData(), 0, ciphertext, 1, 32);
                DataHelper.toLong(ciphertext, 33, 2, clientKeys.size());
                int off = 35;
                byte[] clientKey = new byte[32];
                byte[] clientIVandID = new byte[32];
                for (SimpleDataStructure sds : clientKeys) {
                    if (!(sds instanceof PublicKey)) throw new IllegalArgumentException("BAD DH client key type: " + sds);
                    PublicKey cpk = (PublicKey) sds;
                    if (cpk.getType() != EncType.ECIES_X25519) throw new IllegalArgumentException("BAD DH client key type: " + cpk);
                    SessionKey dh = X25519DH.dh(esk, cpk);
                    System.arraycopy(dh.getData(), 0, clientAuthInput, 0, 32);
                    System.arraycopy(cpk.getData(), 0, clientAuthInput, 32, 32);
                    hkdf.calculate(epk.getData(), clientAuthInput, ELS2_DH, clientKey, clientIVandID, 0);
                    System.arraycopy(clientIVandID, IV_LEN, ciphertext, off, ID_LEN);
                    off += ID_LEN;
                    ChaCha20.encrypt(clientKey, clientIVandID, authcookie, 0, ciphertext, off, authcookie.length);
                    if (_log.shouldDebug()) {
                        _log.debug("DH: Derived client key -> Appended the client ID and encrypted cookie" +
                                   "\n* Key: " + clientKey.length + " bytes * IV: " + IV_LEN +
                                   " bytes * ID: " + ID_LEN + " bytes * Cookie: " + COOKIE_LEN + " bytes");
                    }
                    off += COOKIE_LEN;
                }
            } else {
                // PSK
                // salt
                byte[] authsalt = new byte[32];
                ctx.random().nextBytes(authsalt);
                System.arraycopy(authsalt, 0, ciphertext, 1, 32);
                DataHelper.toLong(ciphertext, 33, 2, clientKeys.size());
                int off = 35;
                byte[] clientKey = new byte[32];
                byte[] clientIVandID = new byte[32];
                for (SimpleDataStructure sds : clientKeys) {
                    if (!(sds instanceof PrivateKey)) throw new IllegalArgumentException("BAD PrivateSigningKey client key type: " + sds);
                    PrivateKey csk = (PrivateKey) sds;
                    if (csk.getType() != EncType.ECIES_X25519) throw new IllegalArgumentException("BAD PrivateSigningKey client key type: " + csk);
                    // HKDF input is 68 bytes                        `
                    // we reuse authInput from above, just replace the first 32 bytes.
                    // subcredential and timestamp remain unchanged
                    System.arraycopy(csk.getData(), 0, authInput, 0, 32);
                    hkdf.calculate(authsalt, authInput, ELS2_PSK, clientKey, clientIVandID, 0);
                    System.arraycopy(clientIVandID, IV_LEN, ciphertext, off, ID_LEN);
                    off += ID_LEN;
                    ChaCha20.encrypt(clientKey, clientIVandID, authcookie, 0, ciphertext, off, authcookie.length);
                    if (_log.shouldDebug()) {
                        _log.debug("PSK: Derived client key -> Appended the client ID and encrypted cookie" +
                                   "\n* Key: " + clientKey.length + " bytes * IV: " + IV_LEN +
                                   " bytes * ID: " + ID_LEN + " bytes * Cookie: " + COOKIE_LEN + " bytes");
                    }
                    off += COOKIE_LEN;
                }
            }
        }
        System.arraycopy(salt, 0, ciphertext, authLen, SALT_LEN);
        ChaCha20.encrypt(key, iv, plaintext, 0, ciphertext, authLen + SALT_LEN, plaintext.length);
        if (_log.shouldDebug()) {
            _log.debug("Encrypt: inner plaintext:\n* " + net.i2p.util.HexDump.dump(plaintext));
            _log.debug("Encrypt: inner ciphertext:\n* " + net.i2p.util.HexDump.dump(ciphertext));
        }

        // layer 1 (outer) encryption
        ctx.random().nextBytes(salt);
        if (authType == BlindData.AUTH_NONE) {
            // reuse input (because there's no authcookie), generate new salt/key/iv
            hkdf.calculate(salt, authInput, ELS2L1K, key, iv, 0);
        } else {
            // get just the subcredential and date
            byte[] l1Input = new byte[36];
            System.arraycopy(authInput, 32, l1Input, 0, 36);
            hkdf.calculate(salt, l1Input, ELS2L1K, key, iv, 0);
        }
        plaintext = ciphertext;
        ciphertext = new byte[SALT_LEN + plaintext.length];
        System.arraycopy(salt, 0, ciphertext, 0, SALT_LEN);
        if (_log.shouldDebug()) {
            _log.debug("Encrypt: Layer 1 -> ChaCha20 key derived * Key: " + key.length +
                       " bytes * IV: " + IV_LEN + " bytes");
        }
        ChaCha20.encrypt(key, iv, plaintext, 0, ciphertext, SALT_LEN, plaintext.length);
        if (_log.shouldDebug()) _log.debug("Encrypt: outer ciphertext:\n* " +
                                           net.i2p.util.HexDump.dump(ciphertext));
        _encryptedData = ciphertext;
    }

    /**
     * <p>Throws IllegalStateException if not initialized.
     *
     * @param csk PrivateKey for DH or PSK, or null if none
     * @throws IllegalStateException if this object holds no encrypted data
     * @throws DataFormatException if the per-client auth entry is missing or unusable, or the
     *                             decrypted data is not a valid LeaseSet
     * @throws IOException if the decrypted inner LeaseSet cannot be read
     */
    private void decrypt(PrivateKey csk) throws DataFormatException, IOException {
        try {
            x_decrypt(csk);
        } catch (IndexOutOfBoundsException ioobe) {
            throw new DataFormatException("ioobe", ioobe);
        }
    }

    /**
     * <p>Throws IllegalStateException if not initialized.
     *
     * @param csk PrivateKey for DH or PSK, or null if none
     * @throws IllegalStateException if this object holds no encrypted data
     * @throws DataFormatException if the per-client auth type or entry is missing or
     *                             unusable, or the decrypted data is not a valid LeaseSet
     * @throws IOException if the decrypted inner LeaseSet cannot be read
     */
    private void x_decrypt(PrivateKey csk) throws DataFormatException, IOException {
        if (_encryptedData == null) throw new IllegalStateException("Not encrypted");
        if (_decryptedLS2 != null) return;
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        byte[] authInput = getHKDFInput(ctx);

        // layer 1 (outer) decryption
        HKDF hkdf = hkdf(ctx);
        byte[] key = new byte[32];
        // use first 12 bytes only
        byte[] iv = new byte[32];
        byte[] ciphertext = _encryptedData;
        byte[] plaintext = new byte[ciphertext.length - SALT_LEN];
        // first 32 bytes of ciphertext are the salt
        hkdf.calculate(ciphertext, authInput, ELS2L1K, key, iv, 0);
        if (_log.shouldDebug()) {
            _log.debug("Decrypt: Layer 1 -> ChaCha20 key derived * Key: " + key.length +
                       " bytes * IV: " + IV_LEN + " bytes");
        }
        ChaCha20.decrypt(key, iv, ciphertext, SALT_LEN, plaintext, 0, plaintext.length);
        if (_log.shouldDebug())
            _log.debug("Decrypt: outer ciphertext:\n* " + net.i2p.util.HexDump.dump(ciphertext));

        int authType = plaintext[0] & 0x0f;
        _authType = authType; // debug
        int authLen;
        if (authType == BlindData.AUTH_NONE) {
            authLen = 1;
        } else {
            if (csk == null) throw new DataFormatException("Per-client auth but no key");
            if (authType != BlindData.AUTH_DH && authType != BlindData.AUTH_PSK) throw new DataFormatException("Per-client auth unsupported type: " + authType);
            if (csk.getType() != EncType.ECIES_X25519) throw new DataFormatException("BAD PrivateSigningKey client key type: " + csk);
            byte[] seed = new byte[32];
            System.arraycopy(plaintext, 1, seed, 0, 32);
            int count = (int) DataHelper.fromLong(plaintext, 33, 2);
            _numKeys = count; // debug
            if (count == 0) throw new DataFormatException("No client entries");
            authLen = 1 + SALT_LEN + 2 + (count * CLIENT_LEN);
            if (_log.shouldDebug()) {
                _log.debug("Auth type: " + authType + " -> Found " + count +
                           " client entries * Salt: " + seed.length + " bytes");
            }
            byte[] clientKey = new byte[32];
            byte[] clientIVandID = new byte[32];
            if (authType == BlindData.AUTH_DH) {
                // seed is public key
                PublicKey epk = new PublicKey(EncType.ECIES_X25519, seed);
                SessionKey dh = X25519DH.dh(csk, epk);
                // HKDF input is 100 bytes
                byte[] clientAuthInput = new byte[64 + authInput.length];
                System.arraycopy(dh.getData(), 0, clientAuthInput, 0, 32);
                // TODO cache pubkey, either in PrivateKey or use KeyPair
                PublicKey cpk = csk.toPublic();
                System.arraycopy(cpk.getData(), 0, clientAuthInput, 32, 32);
                // we copy over end of authInput from above
                // subcredential and timestamp remain unchanged
                System.arraycopy(authInput, 0, clientAuthInput, 64, 36);
                hkdf.calculate(seed, clientAuthInput, ELS2_DH, clientKey, clientIVandID, 0);
            } else {
                // PSK
                // HKDF input is 68 bytes                        `
                // we reuse authInput from above, just replace the first 32 bytes.
                // subcredential and timestamp remain unchanged
                byte[] clientAuthInput = new byte[32 + authInput.length];
                System.arraycopy(csk.getData(), 0, clientAuthInput, 0, 32);
                // we copy over authInput from above
                // subcredential and timestamp remain unchanged
                System.arraycopy(authInput, 0, clientAuthInput, 32, 36);
                hkdf.calculate(seed, clientAuthInput, ELS2_PSK, clientKey, clientIVandID, 0);
            }
            if (_log.shouldDebug()) {
                _log.debug("Looking for a client ID -> ID: " + ID_LEN +
                           " bytes * Key: " + clientKey.length + " bytes");
            }
            int off = 35;
            byte[] clientCookie = null;
            for (int i = 0; i < count; i++) {
                if (DataHelper.eq(clientIVandID, IV_LEN, plaintext, off, ID_LEN)) {
                    clientCookie = new byte[32];
                    System.arraycopy(plaintext, off + ID_LEN, clientCookie, 0, 32);
                    break;
                }
                off += CLIENT_LEN;
            }
            if (clientCookie == null) throw new DataFormatException("Our client auth entry not found");
            if (_log.shouldDebug()) {
                _log.debug("Found client cookie:\n* " + net.i2p.util.HexDump.dump(clientCookie));
            }
            byte[] clientAuthInput = new byte[32 + authInput.length];
            // we copy over end of authInput from above
            // subcredential and timestamp remain unchanged
            System.arraycopy(authInput, 0, clientAuthInput, 32, 36);
            // decrypt clientCookie to clientAuthInput
            ChaCha20.decrypt(clientKey, clientIVandID, clientCookie, 0, clientAuthInput, 0, 32);
            if (_log.shouldDebug()) {
                _log.debug("Decrypted client cookie:\n* " +
                           net.i2p.util.HexDump.dump(clientAuthInput, 0, 32));
            }
            authInput = clientAuthInput;
        }

        // layer 2 (inner) decryption
        // reuse input (because there's no authcookie), get new salt/key/iv
        ciphertext = plaintext;
        plaintext = new byte[ciphertext.length - (authLen + SALT_LEN)];
        byte[] salt = new byte[SALT_LEN];
        System.arraycopy(ciphertext, authLen, salt, 0, SALT_LEN);
        if (_log.shouldDebug()) {
            _log.debug("Deriving the inner layer key -> Inner HKDF salt:\n* " +
                       net.i2p.util.HexDump.dump(salt) +
                       "* Inner HKDF input:\n* " + net.i2p.util.HexDump.dump(authInput));
        }
        hkdf.calculate(salt, authInput, ELS2L2K, key, iv, 0);
        ChaCha20.decrypt(key, iv, ciphertext, authLen + SALT_LEN, plaintext, 0, plaintext.length);
        if (_log.shouldDebug()) _log.debug("Decrypt: inner plaintext:\n* " +
                                           net.i2p.util.HexDump.dump(plaintext));
        ByteArrayInputStream bais = new ByteArrayInputStream(plaintext);
        int type = bais.read();
        LeaseSet2 innerLS2;
        if (type == KEY_TYPE_LS2) innerLS2 = new LeaseSet2();
        else if (type == KEY_TYPE_META_LS2) innerLS2 = new MetaLeaseSet();
        else throw new DataFormatException("BAD decryption or unsupported LeaseSet type: " + type);
        innerLS2.readBytes(bais);
        _decryptedLS2 = innerLS2;
    }

    /**
     * <p>The HKDF input (no per-client auth).
     *
     * @param ctx the context supplying the router and client keys used to derive the subcredential
     * @return 36 bytes
     * @since 0.9.39
     */
    private byte[] getHKDFInput(I2PAppContext ctx) {
        byte[] subcredential = getSubcredential(ctx);
        byte[] rv = new byte[subcredential.length + 4];
        System.arraycopy(subcredential, 0, rv, 0, subcredential.length);
        DataHelper.toLong(rv, subcredential.length, 4, _published / 1000);
        return rv;
    }

    /**
     * <p>The HKDF input (with per-client auth).
     *
     * @param ctx the context supplying the keys used to derive the subcredential
     * @param authcookie 32 bytes
     * @return 68 bytes
     * @since 0.9.41
     */
    private byte[] getHKDFInput(I2PAppContext ctx, byte[] authcookie) {
        byte[] subcredential = getSubcredential(ctx);
        byte[] rv = new byte[authcookie.length + subcredential.length + 4];
        System.arraycopy(authcookie, 0, rv, 0, authcookie.length);
        System.arraycopy(subcredential, 0, rv, authcookie.length, subcredential.length);
        DataHelper.toLong(rv, authcookie.length + subcredential.length, 4, _published / 1000);
        return rv;
    }

    /**
     * <p>The subcredential.
     *
     * @param ctx the context supplying the hash used to derive it
     * @return 32 bytes
     * @throws IllegalStateException if we don't have it
     * @since 0.9.39
     */
    private byte[] getSubcredential(I2PAppContext ctx) {
        if (_unblindedSPK == null) throw new IllegalStateException("No known SigningPrivateKey to decrypt with");
        int spklen = _unblindedSPK.length();
        byte[] in = new byte[spklen + 4];
        System.arraycopy(_unblindedSPK.getData(), 0, in, 0, spklen);
        DataHelper.toLong(in, spklen, 2, _unblindedSPK.getType().getCode());
        DataHelper.toLong(in, spklen + 2, 2, SigType.RedDSA_SHA512_Ed25519.getCode());
        byte[] credential = hash(ctx, CREDENTIAL, in);
        byte[] spk = _signingKey.getData();
        byte[] tmp = new byte[credential.length + spk.length];
        System.arraycopy(credential, 0, tmp, 0, credential.length);
        System.arraycopy(spk, 0, tmp, credential.length, spk.length);
        return hash(ctx, SUBCREDENTIAL, tmp);
    }

    /**
     * <p>Hash with a personalization string.
     *
     * @param ctx the context supplying the SHA implementation
     * @param p the personalization string prepended to the data
     * @param d the data to hash
     * @return 32 bytes
     * @since 0.9.39
     */
    private static byte[] hash(I2PAppContext ctx, byte[] p, byte[] d) {
        byte[] data = new byte[p.length + d.length];
        System.arraycopy(p, 0, data, 0, p.length);
        System.arraycopy(d, 0, data, p.length, d.length);
        byte[] rv = new byte[32];
        ctx.sha().calculateHash(data, 0, data.length, rv, 0);
        return rv;
    }

    /**
     * <p>Sign the structure using the supplied signing key.
     * Overridden because we sign the inner, then blind and encrypt
     * and sign the outer.
     *
     * @param key the signing key
     * @throws IllegalStateException if already signed
     */
    @Override
    public void sign(SigningPrivateKey key) throws DataFormatException {
        sign(key, BlindData.AUTH_NONE, null);
    }

    /**
     * <p>Sign the structure using the supplied signing key.
     * Overridden because we sign the inner, then blind and encrypt
     * and sign the outer.
     *
     * @param key the signing key
     * @param authType 0, 1, or 3, see BlindData
     * @param clientKeys X25519 public keys for DH, private keys for PSK
     * @throws IllegalStateException if already signed
     * @throws DataFormatException if the inner bytes cannot be serialized, or the
     *                             blinded key is not one of the supported signing key types
     * @since 0.9.41
     */
    public void sign(SigningPrivateKey key, int authType, List<? extends SimpleDataStructure> clientKeys) throws DataFormatException {
        // now sign inner with the unblinded key
        // inner LS is always unpublished
        int saveFlags = _flags;
        setUnpublished();
        setBlindedWhenPublished();
        super.sign(key);
        if (_log.shouldDebug()) {
            _log.debug("Created inner: " + super.toString());
            _log.debug("Sign inner with key type: " + key.getType());
            _log.debug("Corresponding pubkey: " + key.toPublic());
            _log.debug("Inner sig: " + _signature);
        }
        encrypt(authType, clientKeys);
        _flags = saveFlags;
        SigningPrivateKey bkey = Blinding.blind(key, _alpha);
        int len = size();
        ByteArrayStream out = new ByteArrayStream(1 + len);
        try {
            // unlike LS1, sig covers type
            out.write(getType());
            writeBytesWithoutSig(out);
        } catch (IOException ioe) {
            throw new DataFormatException("Signature failed", ioe);
        }
        byte[] data = out.toByteArray();
        // now sign outer with the blinded key
        _signature = DSAEngine.getInstance().sign(data, bkey);
        if (_signature == null) throw new DataFormatException("Signature failed with " + key.getType() + " key");
        if (_log.shouldDebug()) {
            _log.debug("Sign outer with the blinded key type: " + bkey.getType());
            _log.debug("Corresponding pubkey: " + bkey.toPublic());
            _log.debug("Outer sig: " + _signature);
        }
    }

    /**
     * <p>Overridden to decrypt if possible, and verify inner sig also.
     * <p>
     * Must call setDestination() prior to this if attempting decryption.
     * Must call setClientKey() prior to this if attempting decryption.
     *
     * @return true if the signature is valid, false if it does not verify
     */
    @Override
    public boolean verifySignature() {
        return verifySignature(_clientPrivateKey);
    }

    /**
     * <p>Decrypt if possible, and verify inner sig also.
     * <p>
     * Must call setDestination() prior to this if attempting decryption.
     *
     * @param clientKey PrivateKey for DH or PSK, or null if none
     * @return true if the signature is valid, false if it does not verify
     * @since 0.9.41
     */
    public boolean verifySignature(PrivateKey clientKey) {
        // TODO use fields in super
        if (_decryptedLS2 != null) {
            return _decryptedLS2.verifySignature();
        }
        if (_log.shouldDebug()) {
            _log.debug("Signature verify outer with key type: " + _signingKey.getType());
            _log.debug("Outer signature: " + _signature);
        }
        if (!super.verifySignature()) {
            if (_log.shouldWarn())
                _log.warn("Encrypted LeaseSet2 outer signature verification failed");
            return false;
        }
        if (_log.shouldInfo())
            _log.info("Encrypted LeaseSet2 outer signature verification succeeded");
        if (_unblindedSPK == null) {
            // Not a finding: an encrypted lease set is encrypted for whoever
            // asked for it, so a router storing or relaying one normally has no
            // key to open it and keeps it exactly as published. This was a
            // WARN, which read as a fault about once a minute on a busy
            // router - 129 times in 133 minutes in one live log.
            if (_log.shouldDebug()) {
                _log.debug("Encrypted LeaseSet2 has no signing key to decrypt with" +
                           " -> Kept as published");
            }
            return true;
        }
        try {
            decrypt(clientKey);
        } catch (DataFormatException dfe) {
            if (_log.shouldWarn())
                _log.warn("Encrypted LeaseSet2 decryption failure -> " + DataHelper.messageOf(dfe));
            return false;
        } catch (IOException ioe) {
            if (_log.shouldWarn())
                _log.warn("Encrypted LeaseSet2 decryption failure -> " + DataHelper.messageOf(ioe));
            return false;
        }
        if (_log.shouldDebug()) {
            _log.debug("Decrypted inner LS2:\n* " + _decryptedLS2);
            _log.debug("Sig verify inner with key: " +
                       _decryptedLS2.getDestination().getSigningPublicKey());
            _log.debug("Inner sig: " + _decryptedLS2.getSignature());
        }
        boolean rv = _decryptedLS2.verifySignature();
        if (!rv) {
            if (_log.shouldWarn())
                _log.warn("Encrypted LeaseSet2 inner signature verification failed");
        } else if (_log.shouldInfo()) {
            _log.info("Encrypted LeaseSet2 inner signature verification succeeded");
        }
        return rv;
    }

    /**
     * <p>Compares this EncryptedLeaseSet with another object for equality.
     */
    @Override
    public boolean equals(Object object) {
        if (object == this) return true;
        if ((object == null) || !(object instanceof EncryptedLeaseSet)) return false;
        EncryptedLeaseSet ls = (EncryptedLeaseSet) object;
        return DataHelper.eq(_signature, ls.getSignature()) && DataHelper.eq(_signingKey, ls.getSigningKey());
    }

    /** <p>The destination has enough randomness in it to use it by itself for speed. */
    @Override
    public int hashCode() {
        if (_encryptionKey == null) {
            return 0;
        }
        return _encryptionKey.hashCode();
    }

    /**
     * <p>Returns a string representation of this EncryptedLeaseSet.
     */
    @Override
    public String toString() {
        StringBuilder buf = new StringBuilder(128);
        boolean decrypted = _decryptedLS2 != null || _destination != null;
        buf.append("Encrypted LeaseSet: ");
        if (_signingKey != null) {
            Hash h = getHash();
            buf.append("\n* Blinded Key: ").append(_signingKey).append("\n* Hash: ").append(h).append("\n* B32: ").append(h.toBase32()).append(!_log.shouldDebug() && !decrypted ? "\n* Status: Not decrypted" : "");
        }
        if (_log.shouldInfo()) {
            if (isOffline()) {
                buf.append("\n* Transient Key: ").append(_transientSigningPublicKey).append("\n* Transient Expires: ").append(Instant.ofEpochMilli(_transientExpires)).append("\n* Offline Signature: ").append(_offlineSignature);
            }
            buf.append("\n* Published: ").append(!isUnpublished()).append("\n* Length: ").append(_encryptedData.length).append("\n* Signature: ").append(_signature).append("\n* Published: ").append(Instant.ofEpochMilli(_published)).append("\n* Expires: ").append(Instant.ofEpochMilli(_expires)).append("\n* Auth Type: ").append(_authType).append("\n* Client Keys: ").append(_numKeys);
            if (_decryptedLS2 != null) {
                if (_secret != null) {
                    buf.append("\n* Secret: set");
                }
                if (_clientPrivateKey != null) {
                    buf.append("\n* Client Private Key: ").append(_clientPrivateKey);
                }
                buf.append("\n* Decrypted LeaseSet:\n").append(_decryptedLS2);
            } else if (_destination != null) {
                buf.append("\n* Destination: ").append(_destination).append("\n* Leases: ").append(getLeaseCount());
                for (int i = 0; i < getLeaseCount(); i++) {
                    buf.append(getLease(i));
                }
            } else {
                buf.append("\n* Status: Not decrypted");
            }
        }
        return buf.toString();
    }
}

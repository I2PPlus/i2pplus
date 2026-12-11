package net.i2p.router.crypto;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.i2p.I2PAppContext;
import net.i2p.crypto.AESEngine;
import net.i2p.crypto.EncType;
import net.i2p.crypto.SessionKeyManager;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;
import net.i2p.data.SessionKey;
import net.i2p.data.SessionTag;
import net.i2p.stat.RateConstants;
import net.i2p.util.Log;
import net.i2p.util.SimpleByteCache;

/**
 * <p>Handles the actual ElGamal+AES encryption and decryption scenarios using the
 * supplied keys and data.
 * <p>
 * No, this does not extend AESEngine or CryptixAESEngine.
 *
 * @since 0.9.38 moved from net.i2p.crypto
 */
public final class ElGamalAESEngine {
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>Smallest possible encrypted result, in bytes. */
    private static final int MIN_ENCRYPTED_SIZE = 80; // smallest possible resulting size
    /** <p>The context supplying the random. */
    private final I2PAppContext _context;
    /** <p>Enforced since release 0.6. */
    public static final int MAX_TAGS_RECEIVED = 200;
    /** <p>Payload length a single ElGamal block can carry, in bytes. */
    private static final int ELG_CLEARTEXT_LENGTH = 222;
    /** <p>Length of one encrypted ElGamal block, in bytes. */
    private static final int ELG_ENCRYPTED_LENGTH = 514;
    /**
     * <p>Creates engine with given context and initializes crypto frequency stats.
     *
     * @param ctx the application context supplying the log and stat managers
     */
    public ElGamalAESEngine(I2PAppContext ctx) {
        _context = ctx;
        _log = _context.logManager().getLog(ElGamalAESEngine.class);

        _context.statManager().createFrequencyStat("crypto.elGamalAES.decryptFailed",
                                                   "How often we fail to decrypt with ElGamal/AES+SessionTag",
                                                   "Encryption", new long[] { RateConstants.ONE_MINUTE });
    }

    /**
     * <p>Decrypt the message using the given private key using tags from the default key manager,
     * which is the router's key manager. Use extreme care if you aren't the router.
     *
     * @param data the encrypted data to decrypt, at least 80 bytes
     * @param targetPrivateKey the ElGamal private key matching the target's public key
     * @return decrypted data or null on failure
     * @throws DataFormatException if the payload cannot be parsed once decrypted
     * @deprecated specify the key manager!
     */
    @Deprecated
    public byte[] decrypt(byte[] data, PrivateKey targetPrivateKey) throws DataFormatException {
        return decrypt(data, targetPrivateKey, _context.sessionKeyManager());
    }

    /**
     * <p>Decrypt the message using the given private key
     * and using tags from the specified key manager.
     * This works according to the
     * ElGamal+AES algorithm in the data structure spec.
     * <p>
     * Warning - use the correct SessionKeyManager. Clients should instantiate their own.
     * Clients using {@link net.i2p.I2PAppContext#sessionKeyManager} may be correlated with the router,
     * unless you are careful to use different keys.
     *
     * @param data the encrypted data to decrypt, at least 80 bytes
     * @param targetPrivateKey the ElGamal private key matching the target's public key
     * @param keyManager the session key manager supplying the tags to try
     * @return decrypted data or null on failure
     * @throws DataFormatException if the payload cannot be parsed once decrypted
     */
    public byte[] decrypt(byte[] data, PrivateKey targetPrivateKey, SessionKeyManager keyManager) throws DataFormatException {
        if (data == null) {
            if (_log.shouldError()) _log.error("Null data being decrypted?");
            return null;
        } else if (data.length < MIN_ENCRYPTED_SIZE) {
            if (_log.shouldWarn())
                _log.warn("Data is less than the minimum size (" + data.length + " < " + MIN_ENCRYPTED_SIZE + ")");
            return null;
        }
        if (targetPrivateKey.getType() != EncType.ELGAMAL_2048)
            return null;

        byte[] tag = new byte[32];
        System.arraycopy(data, 0, tag, 0, 32);
        SessionTag st = new SessionTag(tag);
        SessionKey key = keyManager.consumeTag(st);
        SessionKey foundKey = new SessionKey();
        SessionKey usedKey = new SessionKey();
        Set<SessionTag> foundTags = new HashSet<>();
        byte[] decrypted;
        boolean wasExisting = false;
        final boolean shouldDebug = _log.shouldDebug();
        if (key != null) {
            if (shouldDebug)
                _log.debug("Decrypting an existing session -> Size: " + data.length + " bytes" +
                           "\n* Tag: " + st.fingerprint());

            decrypted = decryptExistingSession(data, key, targetPrivateKey, foundTags, usedKey, foundKey);
            if (decrypted != null) {
                if (!foundTags.isEmpty()) {
                    if (shouldDebug)
                        _log.debug("ElGamal/AES decrypt success with " + st.fingerprint() + "\n* Found " + foundTags.size() + " Tags: " + tagsToString(foundTags));
                    wasExisting = true;
                }
            } else {
                _context.statManager().updateFrequency("crypto.elGamalAES.decryptFailed");
                if (_log.shouldWarn()) {
                    _log.warn("ElGamal decrypt fail: Known Tag " + st.fingerprint() + ", failed decrypt");
                }
            }
        } else if (data.length >= ELG_ENCRYPTED_LENGTH) {
            decrypted = decryptNewSession(data, targetPrivateKey, foundTags, usedKey, foundKey);
            if (decrypted != null) {
                if (!foundTags.isEmpty() && shouldDebug)
                    _log.debug("ElGamal decrypt success!\n* Found " + foundTags.size() + " Tags: " + tagsToString(foundTags));
            } else {
                _context.statManager().updateFrequency("crypto.elGamalAES.decryptFailed");
                if (_log.shouldWarn())
                    _log.warn("ElGamal decrypt fail: Unknown Tag " + st.fingerprint());
            }
        } else {
            return null;
        }

        if (!foundTags.isEmpty()) {
            if (foundKey.getData() != null) {
                if (shouldDebug)
                    _log.debug((wasExisting ? "Found a session key in an existing session's block -> Keys received"
                                            : "Found a session key in a new session's block -> Keys received") +
                               "\n* Key: " + foundKey.length() + " bytes * Tags: " + tagsToString(foundTags));
                keyManager.tagsReceived(foundKey, foundTags);
            } else if (usedKey.getData() != null) {
                if (shouldDebug)
                    _log.debug("Used the session key we already had -> Keys received" +
                               "\n* Key: " + usedKey.length() + " bytes * Tags: " + tagsToString(foundTags));
                keyManager.tagsReceived(usedKey, foundTags);
            }
        }
        return decrypted;
    }

    /**
     * <p>The found tags, formatted for a debug line. SessionTag.toString() base64s 32
     * bytes, so this is built only when the debug line will actually be written -
     * it used to run on every successful decrypt, four times over, with debug off.
     *
     * @param tags the tags found in the decrypted block, in the set's iteration order
     * @return each tag as an eight-character fingerprint, space separated, empty
     *         for no tags
     * @since 0.9.72+
     */
    static String tagsToString(Set<SessionTag> tags) {
        StringBuilder buf = new StringBuilder(tags.size() * 9);
        for (SessionTag t : tags) {
            if (buf.length() > 0) {buf.append(' ');}
            buf.append(t.fingerprint());
        }
        return buf.toString();
    }

    /**
     * <p>Tags only. For MuxedEngine use only.
     *
     * @param data the encrypted data to decrypt, at least 80 bytes
     * @param targetPrivateKey the ElGamal private key matching the target's public key
     * @param keyManager the session key manager supplying the tag to look up
     * @return decrypted data or null on failure
     * @throws DataFormatException if the payload cannot be parsed once decrypted
     * @since 0.9.46
     */
    public byte[] decryptFast(byte[] data, PrivateKey targetPrivateKey,
                              SessionKeyManager keyManager) throws DataFormatException {
        if (data == null)
            return null;
        if (data.length < MIN_ENCRYPTED_SIZE)
            return null;
        byte[] tag = new byte[32];
        System.arraycopy(data, 0, tag, 0, 32);
        SessionTag st = new SessionTag(tag);
        SessionKey key = keyManager.consumeTag(st);
        if (key == null)
            return null;
        SessionKey foundKey = new SessionKey();
        SessionKey usedKey = new SessionKey();
        Set<SessionTag> foundTags = new HashSet<>();
        final boolean shouldDebug = _log.shouldDebug();
        if (shouldDebug)
            _log.debug("Decrypting an existing session -> Tag: " + st.fingerprint() +
                       " * Size: " + data.length + " bytes");
        byte[] decrypted = decryptExistingSession(data, key, targetPrivateKey, foundTags, usedKey, foundKey);
        if (decrypted != null) {
            if (!foundTags.isEmpty() && shouldDebug)
                _log.debug("ElG/AES decrypt success with " + st.fingerprint() + ": " + foundTags.size() + " found tags: " + tagsToString(foundTags));
            if (!foundTags.isEmpty()) {
                if (foundKey.getData() != null) {
                    if (shouldDebug)
                        _log.debug("Existing session decrypt -> Found a session key * Key: " +
                                   foundKey.getData().length + " bytes");
                    keyManager.tagsReceived(foundKey, foundTags);
                } else if (usedKey.getData() != null) {
                    if (shouldDebug)
                        _log.debug("Existing session decrypt -> Used a session key * Key: " +
                                   usedKey.getData().length + " bytes");
                    keyManager.tagsReceived(usedKey, foundTags);
                }
            }
        } else {
            _context.statManager().updateFrequency("crypto.elGamalAES.decryptFailed");
            if (_log.shouldWarn()) {
                _log.warn("ElG decryption failure -> Known tag " + st.fingerprint() + ", failed decrypt");
            }
        }
        return decrypted;
    }

    /**
     * <p>Full ElG only. For MuxedEngine use only.
     *
     * @param data the encrypted data to decrypt, at least 514 bytes
     * @param targetPrivateKey the ElGamal private key matching the target's public key
     * @param keyManager the session key manager recording any tags the payload carries
     * @return decrypted data or null on failure
     * @throws DataFormatException if the payload cannot be parsed once decrypted
     * @since 0.9.46
     */
    public byte[] decryptSlow(byte[] data, PrivateKey targetPrivateKey,
                              SessionKeyManager keyManager) throws DataFormatException {
        if (data == null)
            return null;
        if (data.length < ELG_ENCRYPTED_LENGTH)
            return null;
        SessionKey foundKey = new SessionKey();
        SessionKey usedKey = new SessionKey();
        Set<SessionTag> foundTags = new HashSet<>();
        byte[] decrypted = decryptNewSession(data, targetPrivateKey, foundTags, usedKey, foundKey);
        final boolean shouldDebug = _log.shouldDebug();
        if (decrypted == null) {
            _context.statManager().updateFrequency("crypto.elGamalAES.decryptFailed");
            if (_log.shouldWarn())
                _log.warn("ElG decrypt failure as new session");
        }
        if (!foundTags.isEmpty()) {
            if (shouldDebug)
                _log.debug("ElG decrypt success: " + foundTags.size() + " found tags");
            if (foundKey.getData() != null) {
                if (shouldDebug)
                    _log.debug("New session decrypt -> Found a session key * Key: " +
                               foundKey.getData().length + " bytes");
                keyManager.tagsReceived(foundKey, foundTags);
            } else if (usedKey.getData() != null) {
                if (shouldDebug)
                    _log.debug("New session decrypt -> Used a session key * Key: " +
                               usedKey.getData().length + " bytes");
                keyManager.tagsReceived(usedKey, foundTags);
            }
        }
        return decrypted;
    }

    /**
     * <p>Scenario 1:
     * Begin with 222 bytes, ElG encrypted, containing:
     * <pre>
     * - 32 byte SessionKey
     * - 32 byte pre-IV for the AES
     * - 158 bytes of random padding
     * </pre>
     * After encryption, the ElG section is 514 bytes long.
     * Then encrypt with AES using that session key and the first 16 bytes of the SHA256 of the pre-IV, using
     * the decryptAESBlock method &amp; structure.
     *
     * @param data the encrypted message: the ElGamal-encrypted section first,
     *             then the AES-encrypted section
     * @param targetPrivateKey our private key used to ElGamal-decrypt the
     *                         session key and pre-IV
     * @param foundTags set which is filled with any sessionTags found during decryption
     * @param usedKey out parameter. Data must be unset when called; usedKey.setData() will be called by this method on success.
     * @param foundKey  out parameter. Data must be unset when called; may be filled with a new sessionKey found during decryption
     *
     * @return null if decryption fails
     */
    private byte[] decryptNewSession(byte[] data, PrivateKey targetPrivateKey, Set<SessionTag> foundTags, SessionKey usedKey,
                                    SessionKey foundKey) {
        byte[] elgEncr = new byte[ELG_ENCRYPTED_LENGTH];
        if (data.length > ELG_ENCRYPTED_LENGTH) {
            System.arraycopy(data, 0, elgEncr, 0, ELG_ENCRYPTED_LENGTH);
        } else {
            System.arraycopy(data, 0, elgEncr, ELG_ENCRYPTED_LENGTH - data.length, data.length);
        }
        byte[] elgDecr = _context.elGamalEngine().decrypt(elgEncr, targetPrivateKey);
        if (elgDecr == null) {
            return null;
        }

        int offset = 0;
        byte[] key = new byte[SessionKey.KEYSIZE_BYTES];
        System.arraycopy(elgDecr, offset, key, 0, SessionKey.KEYSIZE_BYTES);
        offset += SessionKey.KEYSIZE_BYTES;
        usedKey.setData(key);
        byte[] preIV = SimpleByteCache.acquire(32);
        System.arraycopy(elgDecr, offset, preIV, 0, 32);
        offset += 32;

        // use alternate calculateHash() method to avoid object churn and caching
        byte[] iv = halfHash(preIV);
        SimpleByteCache.release(preIV);

        // feed the extra bytes into the PRNG
        _context.random().harvester().feedEntropy("ElG/AES", elgDecr, offset, elgDecr.length - offset);

        byte[] aesDecr = decryptAESBlock(data, ELG_ENCRYPTED_LENGTH, data.length - ELG_ENCRYPTED_LENGTH,
                                         usedKey, iv, null, foundTags, foundKey);
        SimpleByteCache.release(iv);

        return aesDecr;
    }

    /**
     * <p>Scenario 2:
     * The data begins with 32 byte session tag, which also serves as the preIV.
     * Then decrypt with AES using that session key and the first 16 bytes of the SHA256 of the pre-IV:
     * <pre>
     * - 2 byte integer specifying the # of session tags
     * - that many 32 byte session tags
     * - 4 byte integer specifying data.length
     * - SHA256 of data
     * - 1 byte flag that, if == 1, is followed by a new SessionKey
     * - data
     * - random bytes, padding the total size to greater than paddedSize with a mod 16 = 0
     * </pre>
     * <p>
     * If anything doesn't match up in decryption, it falls back to decryptNewSession
     *
     * @param data the encrypted message, beginning with the 32-byte session
     *             tag that also serves as the pre-IV
     * @param key the existing session key to decrypt with
     * @param targetPrivateKey our private key for the decryptNewSession
     *                         fallback if the existing key fails
     * @param foundTags set which is filled with any sessionTags found during decryption
     * @param usedKey out parameter. Data must be unset when called; usedKey.setData() will be called by this method on success.
     * @param foundKey  out parameter. Data must be unset when called; may be filled with a new sessionKey found during decryption
     *
     * @return decrypted data or null on failure
     * @throws DataFormatException declared on the method; decryption failures
     *                             are caught and reported as a null return
     */
    private byte[] decryptExistingSession(byte[] data, SessionKey key, PrivateKey targetPrivateKey, Set<SessionTag> foundTags,
                                         SessionKey usedKey, SessionKey foundKey) throws DataFormatException {
        byte[] preIV = SimpleByteCache.acquire(32);
        System.arraycopy(data, 0, preIV, 0, 32);
        // use alternate calculateHash() method to avoid object churn and caching
        byte[] iv = halfHash(preIV);

        byte[] decrypted = decryptAESBlock(data, 32, data.length-32, key, iv, preIV, foundTags, foundKey);
        SimpleByteCache.release(iv);
        SimpleByteCache.release(preIV);
        if (decrypted == null) {
            // it begins with a valid session tag, but thats just a coincidence.
            if (_log.shouldWarn())
                _log.warn("Decrypting looks negative (existing key fails with existing tag) - let's try as a new one");
            byte[] rv = decryptNewSession(data, targetPrivateKey, foundTags, usedKey, foundKey);
            if (_log.shouldWarn()) {
                if (rv == null)
                    _log.warn("Decrypting failed with a known existing tag as either an existing message or a new session");
                else
                    _log.warn("Decrypting succeeded as a new session, even though it used an existing tag!");
            }
            return rv;
        }
        // existing session decrypted successfully!
        usedKey.setData(key.getData());
        return decrypted;
    }

    /**
     * <p>Decrypt the AES data with the session key and IV.  The result should be:
     * <pre>
     * - 2 byte integer specifying the # of session tags
     * - that many 32 byte session tags
     * - 4 byte integer specifying data.length
     * - SHA256 of data
     * - 1 byte flag that, if == 1, is followed by a new SessionKey
     * - data
     * - random bytes, padding the total size to greater than paddedSize with a mod 16 = 0
     * </pre>
     * <p>
     * If anything doesn't match up in decryption, return null.  Otherwise, return
     * the decrypted data and update the session as necessary.  If the sentTag is not null,
     * consume it, but if it is null, record the keys, etc as part of a new session.
     *
     * @param encrypted the encrypted block
     * @param offset the offset of the encrypted data in the buffer
     * @param encryptedLen the length of the encrypted data
     * @param key the session key
     * @param iv the AES initialization vector
     * @param sentTag the tag sent with this message, or null to create a new session
     * @param foundTags set which is filled with any sessionTags found during decryption
     * @param foundKey  out parameter. Data must be unset when called; may be filled with a new sessionKey found during decryption
     * @return decrypted data or null on failure
     */
    // Note: package private for ElGamalTest.testAES()
    byte[] decryptAESBlock(byte[] encrypted, int offset, int encryptedLen, SessionKey key, byte[] iv,
                           byte[] sentTag, Set<SessionTag> foundTags, SessionKey foundKey) {
        byte[] decrypted = new byte[encryptedLen];
        _context.aes().decrypt(encrypted, offset, decrypted, 0, key, iv, encryptedLen);
        try {
            SessionKey newKey = null;
            List<SessionTag> tags = null;

            //ByteArrayInputStream bais = new ByteArrayInputStream(decrypted);
            int cur = 0;
            long numTags = DataHelper.fromLong(decrypted, cur, 2);
            if ((numTags < 0) || (numTags > MAX_TAGS_RECEIVED)) throw new IllegalArgumentException("Invalid number of session tags");
            if (numTags > 0) tags = new ArrayList<>((int)numTags);
            cur += 2;
            if (numTags * SessionTag.BYTE_LENGTH > decrypted.length - 2) {
                throw new IllegalArgumentException("# tags: " + numTags + " is too many for " + (decrypted.length - 2));
            }
            for (int i = 0; i < numTags; i++) {
                byte[] tag = new byte[SessionTag.BYTE_LENGTH];
                System.arraycopy(decrypted, cur, tag, 0, SessionTag.BYTE_LENGTH);
                cur += SessionTag.BYTE_LENGTH;
                tags.add(new SessionTag(tag));
            }
            long len = DataHelper.fromLong(decrypted, cur, 4);
            cur += 4;
            if ((len < 0) || (len > decrypted.length - cur - Hash.HASH_LENGTH - 1))
                throw new IllegalArgumentException("Invalid size of payload (" + len + ", remaining " + (decrypted.length-cur) +")");
            int hashIndex = cur;
            cur += Hash.HASH_LENGTH;
            byte flag = decrypted[cur++];
            if (flag == 0x01) {
                byte[] rekeyVal = new byte[SessionKey.KEYSIZE_BYTES];
                System.arraycopy(decrypted, cur, rekeyVal, 0, SessionKey.KEYSIZE_BYTES);
                cur += SessionKey.KEYSIZE_BYTES;
                newKey = new SessionKey();
                newKey.setData(rekeyVal);
            }
            byte[] unencrData = new byte[(int) len];
            System.arraycopy(decrypted, cur, unencrData, 0, (int)len);
            // use alternate calculateHash() method to avoid object churn and caching
            //Hash calcHash = _context.sha().calculateHash(unencrData);
            byte[] calcHash = SimpleByteCache.acquire(32);
            _context.sha().calculateHash(unencrData, 0, (int) len, calcHash, 0);
            boolean eq = DataHelper.eqCT(decrypted, hashIndex, calcHash, 0, 32);
            SimpleByteCache.release(calcHash);

            if (eq) {
                // everything matches.  w00t.
                if (tags != null)
                    foundTags.addAll(tags);
                if (newKey != null) foundKey.setData(newKey.getData());
                return unencrData;
            }

            throw new RuntimeException("Hash does not match");
        } catch (RuntimeException e) {
            if (_log.shouldWarn()) _log.warn("Unable to decrypt AES block", e);
            return null;
        }
    }

    /**
     * <p>Encrypt the unencrypted data to the target.  The total size returned will be
     * no less than the paddedSize parameter, but may be more.  This method uses the
     * ElGamal+AES algorithm in the data structure spec.
     * <p>
     * Unused externally, only called by below (i.e. newKey is always null).
     *
     * @param data the plaintext to encrypt
     * @param target public key to which the data should be encrypted, must be ELGAMAL_2048.
     * May be null if key and currentTag are non-null.
     *
     * @param key session key to use during encryption
     * @param tagsForDelivery session tags to be associated with the key (or newKey if specified), or null;
     * 200 max enforced at receiver
     *
     * @param currentTag sessionTag to use, or null if it should use ElG (i.e. new session)
     * @param newKey key to be delivered to the target, with which the tagsForDelivery should be associated, or null
     * @param paddedSize minimum size in bytes of the body after padding it (if less than the
     * body's real size, no bytes are appended but the body is not truncated)
     *
     * @return the encrypted data, at least paddedSize bytes and up to 514 bytes larger
     * @throws IllegalArgumentException on bad target EncType
     */
    public byte[] encrypt(byte[] data, PublicKey target, SessionKey key, Set<SessionTag> tagsForDelivery,
                                 SessionTag currentTag, SessionKey newKey, long paddedSize) {
        if (target != null) {
            EncType type = target.getType();
            if (type != EncType.ELGAMAL_2048)
                throw new IllegalArgumentException("Bad public key type " + type);
        }
        if (currentTag == null) {
            if (_log.shouldDebug())
                _log.debug("Current tag is null -> Encrypting as a new session");
            return encryptNewSession(data, target, key, tagsForDelivery, newKey, paddedSize);
        }
        // target unused, using key and tag only
        byte[] rv = encryptExistingSession(data, key, tagsForDelivery, currentTag, newKey, paddedSize);
        if (_log.shouldDebug())
            _log.debug("Existing session encrypt -> Encrypted * Size: " + rv.length +
                       " bytes * Tag: " + currentTag);
        return rv;
    }

    /**
     * <p>Encrypt the data to the target using the given key and deliver the specified tags
     * No new session key
     * This is the one called from GarlicMessageBuilder and is the primary entry point.
     * <p>
     * Re: padded size: The AES block adds at least 39 bytes of overhead to the data, and
     * that is included in the minimum size calculation.
     * <p>
     * In the router, we always use garlic messages. A garlic message with a single
     * clove and zero data is about 84 bytes, so that's 123 bytes minimum. So any paddingSize
     * &lt;= 128 is a no-op as every message will be at least 128 bytes
     * (Streaming, if used, adds more overhead).
     * <p>
     * Outside the router, with a client using its own message format, the minimum size
     * is 48, so any paddingSize &lt;= 48 is a no-op.
     * <p>
     * Not included in the minimum is a 32-byte session tag for an existing session,
     * or a 514-byte ElGamal block and several 32-byte session tags for a new session.
     * So the returned encrypted data will be at least 32 bytes larger than paddedSize.
     *
     * @param data the plaintext to encrypt
     * @param target public key to which the data should be encrypted, must be ELGAMAL_2048.
     *               May be null if key and currentTag are non-null.
     *
     * @param key session key to use during encryption
     * @param tagsForDelivery session tags to be associated with the key or null;
     *                        200 max enforced at receiver
     *
     * @param currentTag sessionTag to use, or null if it should use ElG (i.e. new session)
     * @param paddedSize minimum size in bytes of the body after padding it (if less than the
     *                   body's real size, no bytes are appended but the body is not truncated)
     *
     * @return the encrypted data, at least paddedSize bytes and up to 514 bytes larger
     * @throws IllegalArgumentException on bad target EncType
     */
    public byte[] encrypt(byte[] data, PublicKey target, SessionKey key, Set<SessionTag> tagsForDelivery,
                                 SessionTag currentTag, long paddedSize) {
        return encrypt(data, target, key, tagsForDelivery, currentTag, null, paddedSize);
    }

    /**
     * <p>Encrypt the data to the target using the given key and deliver the specified tags
     * No new session key
     * No current tag (encrypt as new session).
     *
     * @param data the plaintext to encrypt
     * @param target public key to encrypt to, must be ELGAMAL_2048
     * @param key session key to use during encryption
     * @param tagsForDelivery session tags to be associated with the key or null;
     * 200 max enforced at receiver
     * @param paddedSize minimum size in bytes of the body after padding it
     *
     * @return the encrypted data, at least paddedSize bytes and up to 514 bytes larger
     * @throws IllegalArgumentException on bad target EncType
     * @deprecated unused
     */
    @Deprecated
    public byte[] encrypt(byte[] data, PublicKey target, SessionKey key, Set<SessionTag> tagsForDelivery, long paddedSize) {
        return encrypt(data, target, key, tagsForDelivery, null, null, paddedSize);
    }

    /**
     * <p>Encrypt the data to the target using the given key delivering no tags
     * No new session key
     * No current tag (encrypt as new session).
     *
     * @param data the plaintext to encrypt
     * @param target public key to encrypt to, must be ELGAMAL_2048
     * @param key session key to use during encryption
     * @param paddedSize minimum size in bytes of the body after padding it
     *
     * @return the encrypted data, at least paddedSize bytes and up to 514 bytes larger
     * @throws IllegalArgumentException on bad target EncType
     * @deprecated unused
     */
    @Deprecated
    public byte[] encrypt(byte[] data, PublicKey target, SessionKey key, long paddedSize) {
        return encrypt(data, target, key, null, null, null, paddedSize);
    }

    /**
     * <p>Scenario 1:
     * Begin with 222 bytes, ElG encrypted, containing:
     * <pre>
     * - 32 byte SessionKey
     * - 32 byte pre-IV for the AES
     * - 158 bytes of random padding
     * </pre>
     * After encryption, the ElG section is 514 bytes long.
     * Then encrypt the following with AES using that session key and the first 16 bytes of the SHA256 of the pre-IV:
     * <pre>
     * - 2 byte integer specifying the # of session tags
     * - that many 32 byte session tags
     * - 4 byte integer specifying data.length
     * - SHA256 of data
     * - 1 byte flag that, if == 1, is followed by a new SessionKey
     * - data
     * - random bytes, padding the total size to greater than paddedSize with a mod 16 = 0
     * </pre>
     *
     * @param data the plaintext to encrypt into the AES section
     * @param target public key of the recipient, must be ELGAMAL_2048
     * @param key the new session key, delivered to the target in the ElGamal
     *            section and used for the AES section
     * @param tagsForDelivery session tags to be associated with the key or null;
     *                        200 max enforced at receiver
     * @param newKey a further session key to deliver to the target, or null for
     *               no rekey block
     * @param paddedSize minimum size in bytes of the AES section after padding it
     *
     * @return the 514-byte ElGamal section followed by the encrypted AES section
     */
    private byte[] encryptNewSession(byte[] data, PublicKey target, SessionKey key, Set<SessionTag> tagsForDelivery,
                                    SessionKey newKey, long paddedSize) {
        byte[] elgSrcData = new byte[ELG_CLEARTEXT_LENGTH];
        System.arraycopy(key.getData(), 0, elgSrcData, 0, SessionKey.KEYSIZE_BYTES);
        // get both the preIV and the padding at once, then copy to the preIV array
        _context.random().nextBytes(elgSrcData, SessionKey.KEYSIZE_BYTES, ELG_CLEARTEXT_LENGTH - SessionKey.KEYSIZE_BYTES);
        byte[] preIV = SimpleByteCache.acquire(32);
        System.arraycopy(elgSrcData, SessionKey.KEYSIZE_BYTES, preIV, 0, 32);

        byte[] elgEncr = _context.elGamalEngine().encrypt(elgSrcData, target);
        if (elgEncr.length < ELG_ENCRYPTED_LENGTH) {
            // ??? ElGamalEngine.encrypt() always returns 514 bytes
            byte[] elg = new byte[ELG_ENCRYPTED_LENGTH];
            int diff = elg.length - elgEncr.length;
            System.arraycopy(elgEncr, 0, elg, diff, elgEncr.length);
            elgEncr = elg;
        }

        // should we also feed the encrypted elG block into the harvester?

        // use alternate calculateHash() method to avoid object churn and caching
        byte[] iv = halfHash(preIV);
        SimpleByteCache.release(preIV);

        byte[] aesEncr = encryptAESBlock(data, key, iv, tagsForDelivery, newKey, paddedSize);
        SimpleByteCache.release(iv);

        byte[] rv = new byte[elgEncr.length + aesEncr.length];
        System.arraycopy(elgEncr, 0, rv, 0, elgEncr.length);
        System.arraycopy(aesEncr, 0, rv, elgEncr.length, aesEncr.length);
        return rv;
    }

    /**
     * <p>Scenario 2:
     * Begin with 32 byte session tag, which also serves as the preIV.
     * Then encrypt with AES using that session key and the first 16 bytes of the SHA256 of the pre-IV:
     * <pre>
     * - 2 byte integer specifying the # of session tags
     * - that many 32 byte session tags
     * - 4 byte integer specifying data.length
     * - SHA256 of data
     * - 1 byte flag that, if == 1, is followed by a new SessionKey
     * - data
     * - random bytes, padding the total size to greater than paddedSize with a mod 16 = 0
     * </pre>
     *
     * @param data the plaintext to encrypt into the AES section
     * @param key the existing session key used for the AES section
     * @param tagsForDelivery session tags to be associated with the key or null;
     *                        200 max enforced at receiver
     * @param currentTag the session tag identifying the existing session, also
     *                   used as the pre-IV
     * @param newKey a new session key to deliver to the target, or null for no
     *               rekey block
     * @param paddedSize minimum size in bytes of the AES section after padding it
     *
     * @return the encrypted AES section with the 32-byte session tag copied over
     *         the reserved prefix
     */
    private byte[] encryptExistingSession(byte[] data, SessionKey key, Set<SessionTag> tagsForDelivery,
                                         SessionTag currentTag, SessionKey newKey, long paddedSize) {
        byte[] rawTag = currentTag.getData();

        // use alternate calculateHash() method to avoid object churn and caching
        //Hash ivHash = _context.sha().calculateHash(rawTag);
        byte[] iv = halfHash(rawTag);

        byte[] aesEncr = encryptAESBlock(data, key, iv, tagsForDelivery, newKey, paddedSize, SessionTag.BYTE_LENGTH);
        SimpleByteCache.release(iv);
        // that prepended SessionTag.BYTE_LENGTH bytes at the beginning of the buffer
        System.arraycopy(rawTag, 0, aesEncr, 0, rawTag.length);
        return aesEncr;
    }

    /**
     * <p>Generate the first 16 bytes of the SHA-256 hash of the data.
     * <p>
     * Here we are careful to use the SHA256Generator method that does not
     * generate a Hash object or cache the result.
     *
     * @param preIV the 32 byte pre-IV to hash, from the byte cache; the caller
     *              should call {@link net.i2p.util.SimpleByteCache#release(byte[])} on it after use
     * @return a 16 byte array from the byte cache; the caller should call
     *         {@link net.i2p.util.SimpleByteCache#release(byte[])} on it after use
     * @since 0.8.9
     */
    private byte[] halfHash(byte[] preIV) {
        byte[] ivHash = SimpleByteCache.acquire(32);
        _context.sha().calculateHash(preIV, 0, 32, ivHash, 0);
        byte[] iv = SimpleByteCache.acquire(16);
        System.arraycopy(ivHash, 0, iv, 0, 16);
        SimpleByteCache.release(ivHash);
        return iv;
    }

    /**
     * <p>For both scenarios, this method encrypts the AES area using the given key, iv
     * and making sure the resulting data is at least as long as the paddedSize and
     * also mod 16 bytes.  The contents of the encrypted data is:
     * <pre>
     * - 2 byte integer specifying the # of session tags
     * - that many 32 byte session tags
     * - 4 byte integer specifying data.length
     * - SHA256 of data
     * - 1 byte flag that, if == 1, is followed by a new SessionKey
     * - data
     * - random bytes, padding the total size to greater than paddedSize with a mod 16 = 0
     * </pre>
     * <p>
     * Note: package private for {@code ElGamalTest.testAES()}
     *
     * @param data the plaintext to encrypt into the AES area
     * @param key the AES session key to encrypt with
     * @param iv the 16 byte AES initialization vector
     * @param tagsForDelivery session tags to be associated with the key or null;
     * 200 max enforced at receiver
     * @param newKey key to deliver to the target, or null for no new key block
     * @param paddedSize minimum size in bytes of the AES area after padding
     * @return the encrypted AES area, or null on encryption failure
     */
    final byte[] encryptAESBlock(byte[] data, SessionKey key, byte[] iv, Set<SessionTag> tagsForDelivery, SessionKey newKey,
                                        long paddedSize) {
        return encryptAESBlock(data, key, iv, tagsForDelivery, newKey, paddedSize, 0);
    }

    /**
     * <p>Encrypt the AES area with the given key and IV, reserving the specified
     * number of bytes at the beginning of the result for the session tag prefix.
     *
     * @param data the plaintext to encrypt into the AES area
     * @param key the AES session key to encrypt with
     * @param iv the 16 byte AES initialization vector
     * @param tagsForDelivery session tags to be associated with the key or null;
     *                        200 max enforced at receiver
     * @param newKey key to deliver to the target, or null for no new key block
     * @param paddedSize minimum size in bytes of the AES area after padding
     * @param prefixBytes number of bytes reserved unwritten at the start of the
     *                    result for the caller to prepend the session tag, 0 if none
     *
     * @return the encrypted AES area, preceded by prefixBytes unwritten bytes
     */
    private final byte[] encryptAESBlock(byte[] data, SessionKey key, byte[] iv, Set<SessionTag> tagsForDelivery, SessionKey newKey,
                                        long paddedSize, int prefixBytes) {
        int tagCount = (tagsForDelivery != null) ? tagsForDelivery.size() : 0;
        int size = 2 // sizeof(tags)
                 + SessionTag.BYTE_LENGTH * tagCount
                 + 4 // payload length
                 + Hash.HASH_LENGTH
                 + (newKey == null ? 1 : 1 + SessionKey.KEYSIZE_BYTES)
                 + data.length;
        int totalSize = size + AESEngine.getPaddingSize(size, paddedSize);

        byte[] aesData = new byte[totalSize + prefixBytes];

        int cur = prefixBytes;
        DataHelper.toLong(aesData, cur, 2, tagCount);
        cur += 2;
        if (tagsForDelivery != null && !tagsForDelivery.isEmpty()) {
            for (SessionTag tag : tagsForDelivery) {
                System.arraycopy(tag.getData(), 0, aesData, cur, SessionTag.BYTE_LENGTH);
                cur += SessionTag.BYTE_LENGTH;
            }
        }
        DataHelper.toLong(aesData, cur, 4, data.length);
        cur += 4;
        // use alternate calculateHash() method to avoid object churn and caching
        //Hash hash = _context.sha().calculateHash(data);
        //System.arraycopy(hash.getData(), 0, aesData, cur, Hash.HASH_LENGTH);
        _context.sha().calculateHash(data, 0, data.length, aesData, cur);
        cur += Hash.HASH_LENGTH;

        if (newKey == null) {
            aesData[cur++] = 0x00; // don't rekey
        } else {
            aesData[cur++] = 0x01; // rekey
            System.arraycopy(newKey.getData(), 0, aesData, cur, SessionKey.KEYSIZE_BYTES);
            cur += SessionKey.KEYSIZE_BYTES;
        }
        System.arraycopy(data, 0, aesData, cur, data.length);
        cur += data.length;

        byte[] padding = AESEngine.getPadding(_context, size, paddedSize);
        System.arraycopy(padding, 0, aesData, cur, padding.length);

        //Hash h = _context.sha().calculateHash(data);
        _context.aes().encrypt(aesData, prefixBytes, aesData, prefixBytes, key, iv, aesData.length - prefixBytes);
        return aesData;
    }

}

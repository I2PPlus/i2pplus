package net.i2p.data.i2np;

import com.southernstorm.noise.protocol.ChaChaPolyCipherState;
import java.security.GeneralSecurityException;
import java.util.Properties;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.SessionKey;

/**
 * <p>Class that creates an encrypted tunnel build message record.
 * <p>
 * There is no separate reply message on the wire: each hop writes its answer
 * into a free slot of the build request it is forwarding, so the message coming
 * back carries one record per hop, each encrypted with that hop's own reply key.
 * The long format has eight slots of 528 bytes; the short format's records are
 * 218 bytes and the message carries its record count. The drawing is that
 * message and the record each hop fills in; the tables below give the offsets
 * for all three reply formats.
 * <figure class="diagram">
 * <svg class="dgm" viewBox="0 0 940 200" role="img" aria-labelledby="buildresp-title buildresp-desc" xmlns="http://www.w3.org/2000/svg" style="min-width:940px">
 * <title id="buildresp-title">A build request coming back with one record per hop</title>
 * <desc id="buildresp-desc">Each hop writes an encrypted record into a free slot of the build
 * request it forwards, so the message returning to the requester carries one record per
 * hop, each keyed to that hop. Widths are not to scale.</desc>
 * <defs>
 * <marker id="buildresp-head" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse"><path class="dgm-head" d="M 0 0 L 10 5 L 0 10 z"/></marker>
 * </defs>
 * <text class="dgm-heading" x="55" y="22">One message, one slot per hop</text>
 * <rect class="dgm-boundary" x="47" y="32" width="908" height="76" rx="6"/>
 * <g class="dgm-arrow">
 * <line x1="130" y1="96" x2="130" y2="124" marker-end="url(#buildresp-head)"/>
 * </g>
 * <text class="dgm-label" x="130" y="115" text-anchor="middle">DECRYPTS</text>
 * <rect class="dgm-store" x="55" y="40" width="150" height="56" rx="6"/>
 * <text class="dgm-name" x="130" y="62" text-anchor="middle">hop 1</text>
 * <text class="dgm-sub" x="130" y="80" text-anchor="middle">its reply key</text>
 * <rect class="dgm-store" x="217" y="40" width="150" height="56" rx="6"/>
 * <text class="dgm-name" x="292" y="62" text-anchor="middle">hop 2</text>
 * <text class="dgm-sub" x="292" y="80" text-anchor="middle">its reply key</text>
 * <rect class="dgm-store" x="379" y="40" width="150" height="56" rx="6"/>
 * <text class="dgm-name" x="454" y="62" text-anchor="middle">hop 3</text>
 * <text class="dgm-sub" x="454" y="80" text-anchor="middle">its reply key</text>
 * <rect class="dgm-store" x="541" y="40" width="150" height="56" rx="6"/>
 * <text class="dgm-name" x="616" y="62" text-anchor="middle">hop 4</text>
 * <text class="dgm-sub" x="616" y="80" text-anchor="middle">its reply key</text>
 * <text class="dgm-heading" x="731" y="80">8 records, 528 B each</text>
 * <rect class="dgm-focal" x="55" y="130" width="380" height="56" rx="6"/>
 * <text class="dgm-name" x="245" y="152" text-anchor="middle">options, then padding</text>
 * <text class="dgm-sub" x="245" y="170" text-anchor="middle">bytes 0-510</text>
 * <rect class="dgm-node" x="447" y="130" width="140" height="56" rx="6"/>
 * <text class="dgm-name" x="517" y="152" text-anchor="middle">status</text>
 * <text class="dgm-sub" x="517" y="170" text-anchor="middle">byte 511</text>
 * <rect class="dgm-store" x="599" y="130" width="140" height="56" rx="6"/>
 * <text class="dgm-name" x="669" y="152" text-anchor="middle">Poly1305 tag</text>
 * <text class="dgm-sub" x="669" y="170" text-anchor="middle">bytes 512-527</text>
 * </svg>
 * </figure>
 * <p>
 * A hop that rejects the build answers with a nonzero status rather than staying
 * silent, and the requester reads one record per hop, so the hop that refused
 * names itself instead of leaving a gap to infer.
 * <table class="doc-table">
 * <caption>Reply record, ElGamal, AES-256-CBC, 528 bytes</caption>
 * <thead><tr><th>Bytes</th><th>Field</th></tr></thead>
 * <tbody>
 * <tr><td>0-31</td><td>SHA-256 of bytes 32-527, so a corrupted record fails the hash</td></tr>
 * <tr><td>32-526</td><td>random padding</td></tr>
 * <tr><td>527</td><td>status, 0 for success</td></tr>
 * </tbody>
 * </table>
 * <table class="doc-table">
 * <caption>Reply record, ECIES long, ChaCha20-Poly1305, 528 bytes</caption>
 * <thead><tr><th>Bytes</th><th>Field</th></tr></thead>
 * <tbody>
 * <tr><td>0-x</td><td>build options, empty today, then random padding to 510</td></tr>
 * <tr><td>511</td><td>status, 0 for success</td></tr>
 * <tr><td>512-527</td><td>Poly1305 tag over bytes 0-510</td></tr>
 * </tbody>
 * </table>
 * <table class="doc-table">
 * <caption>Reply record, ECIES short, ChaCha20-Poly1305, 218 bytes</caption>
 * <thead><tr><th>Bytes</th><th>Field</th></tr></thead>
 * <tbody>
 * <tr><td>0-x</td><td>build options, empty today, then random padding to 200</td></tr>
 * <tr><td>201</td><td>status, 0 for success</td></tr>
 * <tr><td>202-217</td><td>Poly1305 tag over bytes 0-201</td></tr>
 * </tbody>
 * </table>
 * <p>
 * The short record has no room for a nonce of its own, so the slot number the
 * record was written into is used as the ChaCha20 nonce, and the requester
 * decrypts each slot with the nonce that slot number implies.
 */
public class BuildResponseRecord {

    /**
     * <p>Creates a new AES-encrypted response record.
     * Create a new encrypted response.
     * AES only for ElGamal routers.
     * @param ctx the application context
     * @param status the response 0-255
     * @param replyKey the session key for reply encryption
     * @param replyIV 16 bytes IV
     * @param responseMessageId unused except for debugging
     * @return a 528-byte response record
     */
    public static EncryptedBuildRecord create(I2PAppContext ctx, int status, SessionKey replyKey,
                                              byte[] replyIV, long responseMessageId) {
        byte[] rv = new byte[TunnelBuildReplyMessage.RECORD_SIZE];
        ctx.random().nextBytes(rv, Hash.HASH_LENGTH, TunnelBuildReplyMessage.RECORD_SIZE - Hash.HASH_LENGTH - 1);
        rv[TunnelBuildMessage.RECORD_SIZE-1] = (byte) status;
        // rv = AES(SHA256(padding+status) + padding + status, replyKey, replyIV)
        ctx.sha().calculateHash(rv, Hash.HASH_LENGTH, rv.length - Hash.HASH_LENGTH, rv, 0);
        ctx.aes().encrypt(rv, 0, rv, 0, replyKey, replyIV, rv.length);
        return new EncryptedBuildRecord(rv);
    }

    /**
     * <p>Creates a new ChaCha/Poly-encrypted response record (long format).
     * Create a new encrypted response (long record).
     * ChaCha/Poly only for ECIES routers.
     * @param ctx the application context
     * @param status the response 0-255
     * @param replyKey the session key for reply encryption
     * @param replyAD 32 bytes associated data
     * @param options 511 bytes max when serialized
     * @return a 528-byte response record
     * @throws IllegalArgumentException if options too big or on encryption failure
     * @since 0.9.48
     */
    public static EncryptedBuildRecord create(I2PAppContext ctx, int status, SessionKey replyKey,
                                              byte[] replyAD, Properties options) {
        byte[] rv = new byte[TunnelBuildReplyMessage.RECORD_SIZE];
        int off;
        try {
            off = DataHelper.toProperties(rv, 0, options);
        } catch (Exception e) {
            throw new IllegalArgumentException("options", e);
        }
        int sz = TunnelBuildReplyMessage.RECORD_SIZE - off - 1;
        if (sz > 0)
            ctx.random().nextBytes(rv, off, sz);
        else if (sz < 0)
            throw new IllegalArgumentException("options");
        rv[TunnelBuildMessage.RECORD_SIZE - 17] = (byte) status;
        boolean ok = encryptAEADBlock(replyAD, rv, replyKey);
        if (!ok)
            throw new IllegalArgumentException("encrypt fail");
        return new EncryptedBuildRecord(rv);
    }

    /**
     * <p>Creates a new ChaCha/Poly-encrypted response record (short format).
     * Create a new encrypted response (short record).
     * ChaCha/Poly only for ECIES routers.
     * @param ctx the application context
     * @param status the response 0-255
     * @param replyKey the session key for reply encryption
     * @param replyAD 32 bytes associated data
     * @param options 116 bytes max when serialized
     * @param slot the slot number, 0-7
     * @return a 218-byte response record
     * @throws IllegalArgumentException if options too big or on encryption failure
     * @since 0.9.51
     */
    public static ShortEncryptedBuildRecord createShort(I2PAppContext ctx, int status, SessionKey replyKey,
                                                        byte[] replyAD, Properties options, int slot) {
        byte[] rv = new byte[ShortTunnelBuildMessage.SHORT_RECORD_SIZE];
        int off;
        try {
            off = DataHelper.toProperties(rv, 0, options);
        } catch (Exception e) {
            throw new IllegalArgumentException("options", e);
        }
        int sz = ShortTunnelBuildMessage.SHORT_RECORD_SIZE - off - 1;
        if (sz > 0)
            ctx.random().nextBytes(rv, off, sz);
        else if (sz < 0)
            throw new IllegalArgumentException("options");
        rv[ShortTunnelBuildMessage.SHORT_RECORD_SIZE - 17] = (byte) status;
        boolean ok = encryptAEADBlock(replyAD, rv, replyKey, slot);
        if (!ok)
            throw new IllegalArgumentException("encrypt fail");
        return new ShortEncryptedBuildRecord(rv);
    }

    /**
     * <p>Encrypts a standard record using ChaCha/Poly.
     * Encrypts in place.
     * Handles standard (528) byte records only.
     * @param ad non-null associated data (32 bytes)
     * @param data 528 bytes, data will be encrypted in place
     * @param key the session key for encryption
     * @return true on success, false on encryption failure
     * @throws IllegalArgumentException if data length is incorrect
     * @since 0.9.48
     */
    private static final boolean encryptAEADBlock(byte[] ad, byte[] data, SessionKey key) {
        if (data.length != EncryptedBuildRecord.LENGTH)
            throw new IllegalArgumentException();
        ChaChaPolyCipherState chacha = new ChaChaPolyCipherState();
        chacha.initializeKey(key.getData(), 0);
        try {
            chacha.encryptWithAd(ad, data, 0, data, 0, data.length - 16);
        } catch (GeneralSecurityException e) {
            return false;
        } finally {
            chacha.destroy();
        }
        return true;
    }

    /**
     * <p>Decrypts a standard ChaCha/Poly-encrypted record.
     * ChaCha/Poly only for ECIES routers.
     * Handles standard (528) byte records only.
     * Decrypts in place.
     * Status will be rec.getData()[511].
     * Properties will be at rec.getData()[0].
     * @param rec 528 bytes, data will be decrypted in place
     * @param key the session key for decryption
     * @param ad non-null associated data (32 bytes)
     * @return true on success, false on decryption failure
     * @throws IllegalArgumentException if record length is incorrect
     * @since 0.9.48
     */
    public static boolean decrypt(EncryptedBuildRecord rec, SessionKey key, byte[] ad) {
        if (rec.length() != EncryptedBuildRecord.LENGTH)
            throw new IllegalArgumentException();
        ChaChaPolyCipherState chacha = new ChaChaPolyCipherState();
        chacha.initializeKey(key.getData(), 0);
        try {
            // this is safe to do in-place, it checks the mac before starting decryption
            byte[] data = rec.getData();
            chacha.decryptWithAd(ad, data, 0, data, 0, rec.length());
        } catch (GeneralSecurityException e) {
            return false;
        } finally {
            chacha.destroy();
        }
        return true;
    }

    /**
     * <p>Encrypts a short record using ChaCha/Poly.
     * Encrypts in place.
     * Handles short (218) byte records only.
     * @param ad non-null associated data (32 bytes)
     * @param data 218 bytes, data will be encrypted in place
     * @param key the session key for encryption
     * @param nonce the slot number, 0-7
     * @return true on success, false on encryption failure
     * @throws IllegalArgumentException if data length or nonce is invalid
     * @since 0.9.51
     */
    private static final boolean encryptAEADBlock(byte[] ad, byte[] data, SessionKey key, int nonce) {
        if (data.length != ShortEncryptedBuildRecord.LENGTH || nonce < 0 || nonce > 7)
            throw new IllegalArgumentException();
        ChaChaPolyCipherState chacha = new ChaChaPolyCipherState();
        chacha.initializeKey(key.getData(), 0);
        chacha.setNonce(nonce);
        try {
            chacha.encryptWithAd(ad, data, 0, data, 0, data.length - 16);
        } catch (GeneralSecurityException e) {
            return false;
        } finally {
            chacha.destroy();
        }
        return true;
    }

    /**
     * <p>Decrypts a short ChaCha/Poly-encrypted record.
     * ChaCha/Poly only for ECIES routers.
     * Handles short (218) byte records only.
     * Decrypts in place.
     * Status will be rec.getData()[201].
     * Properties will be at rec.getData()[0].
     * @param rec 218 bytes, data will be decrypted in place
     * @param key the session key for decryption
     * @param ad non-null associated data (32 bytes)
     * @param nonce the slot number, 0-7
     * @return true on success, false on decryption failure
     * @throws IllegalArgumentException if record length or nonce is invalid
     * @since 0.9.51
     */
    public static boolean decrypt(EncryptedBuildRecord rec, SessionKey key, byte[] ad, int nonce) {
        if (rec.length() != ShortEncryptedBuildRecord.LENGTH || nonce < 0 || nonce > 7)
            throw new IllegalArgumentException();
        ChaChaPolyCipherState chacha = new ChaChaPolyCipherState();
        chacha.initializeKey(key.getData(), 0);
        chacha.setNonce(nonce);
        try {
            // this is safe to do in-place, it checks the mac before starting decryption
            byte[] data = rec.getData();
            chacha.decryptWithAd(ad, data, 0, data, 0, rec.length());
        } catch (GeneralSecurityException e) {
            return false;
        } finally {
            chacha.destroy();
        }
        return true;
    }

    /**
     * <p>Utility class - prevent instantiation.
     */
    private BuildResponseRecord() {}
}

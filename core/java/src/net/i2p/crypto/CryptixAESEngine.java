package net.i2p.crypto;

/*
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 */

import freenet.support.CPUInformation.CPUID;
import freenet.support.CPUInformation.UnknownCPUException;

import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.data.SessionKey;
import net.i2p.util.Log;
import net.i2p.util.SimpleByteCache;
import net.i2p.util.SystemVersion;

import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.LinkedBlockingQueue;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * <p>AES encryption engine using Cryptix's Rijndael implementation with CBC mode.
 * Supports 128-bit block size with 16-byte IV. No padding is provided.
 *
 */
public final class CryptixAESEngine extends AESEngine {
    /** <p>Initialized ciphers ready for reuse. */
    private final LinkedBlockingQueue<Cipher> _ciphers;

    /** <p>Smallest message where the system AES is worth using, in bytes. */
    private static final int MIN_SYSTEM_AES_LENGTH = 640;
    /** <p>True to use the JVM's AES when it is genuinely faster. */
    private static final boolean USE_SYSTEM_AES = hasAESNI() && CryptoCheck.isUnlimited();

    /** <p>Whether initialized ciphers are pooled. */
    private static final boolean CACHE = true;
    /** <p>Ciphers held for reuse. */
    private static final int CACHE_SIZE = 8;

    /**
     * <p>Upper bound on the per-session {@link SecretKeySpec} memo cache. Plenty
     * for the handful of concurrent transport and session keys the router
     * works with at any moment. Package-visible for the unit tests.
     *
     * @since 0.9.71+
     */
    static final int KEY_SPEC_CACHE_SIZE = 64;

    /**
     * <p>Memoized {@link SecretKeySpec} per {@link SessionKey} for the system-AES
     * path.
     * <p>
     * Why memoize at all: building the spec clones the key material, but
     * {@link SecretKeySpec#getEncoded} returns the spec's *internal* array,
     * so a reused instance passes the same byte[] reference to
     * {@link Cipher#init} and skips JCE makeSessionKey re-expansion of the
     * 256-bit key on every JVM-path encrypt/decrypt.
     * <p>
     * This cache is deliberately NOT the same as
     * {@link SessionKey#getPreparedKey}, which is owned by the legacy Cryptix
     * path and lives per SessionKey - keep the two fast paths decoupled.
     * {@link SessionKey} equality is value-based, so distinct-but-identical
     * keys share one spec (their bytes are equal, so sharing is correct).
     * <p>
     * DO NOT make this map access-ordered: with accessOrder=true, {@code get()}
     * counts as a structural modification, so every lookup would need a lock
     * and that would serialize every AES op of at least
     * {@link #MIN_SYSTEM_AES_LENGTH} bytes across the whole router. Insertion
     * order keeps lookups lock-free and eviction drops the eldest, not the
     * coldest.
     *
     * @since 0.9.71+
     */
    private final Map<SessionKey, SecretKeySpec> _keySpecs = new LinkedHashMap<>(16, 0.75f, false);

    /**
     * <p>Lock-free read side of the {@link #_keySpecs} memo. Written only inside
     * the {@code synchronized(_keySpecs)} miss path, so it is always a mirror
     * of {@link #_keySpecs} (plus, transiently, the entry being evicted).
     * Bounded by the same {@link #KEY_SPEC_CACHE_SIZE}.
     *
     * @since 0.9.71+
     */
    private final ConcurrentMap<SessionKey, SecretKeySpec> _keySpecReads = new ConcurrentHashMap<>(KEY_SPEC_CACHE_SIZE);

    /**
     * <p>Check for AES support in processor and JVM.
     * <p>
     * On x86-64 this consults CPUID when libjcpuid is available; a missing
     * helper library must not silently disable the JDK path, so the JDK's own
     * implementation (AES-NI intrinsics where present, tables otherwise) is
     * assumed instead - it is at least as good as the bundled Cryptix tables.
     * On other 64-bit ABIs (notably AArch64, which has AES in the base ISA)
     * the JDK path is used as well. 32-bit and non-mainstream JVMs keep the
     * Cryptix tables.
     *
     * @return whether the JDK Cipher path should be used
     * @since 0.9.14
     */
    private static boolean hasAESNI() {
        if (SystemVersion.is64Bit() && SystemVersion.isJava7() &&
            !SystemVersion.isApache() && !SystemVersion.isGNU()) {
            if (SystemVersion.isX86()) {
                try {
                    return CPUID.getInfo().hasAES();
                } catch (UnknownCPUException e) {
                    return true;
                }
            }
            return true;
        }
        return false;
    }

    /**
     * <p>Create the engine, allocating the cipher cache only when the system AES-NI
     * provider is in use.
     *
     * @param context the app context supplying the provider and the RNG
     */
    public CryptixAESEngine(I2PAppContext context) {
        super(context);
        _ciphers = USE_SYSTEM_AES ? new LinkedBlockingQueue<>(CACHE_SIZE) : null;
    }

    /**
     * <p>Encrypt the payload with the session key.
     *
     * @param iv must be 16 bytes
     * @param length must be a multiple of 16
     */
    @Override
    public void encrypt(byte[] payload, int payloadIndex, byte[] out, int outIndex, SessionKey sessionKey, byte[] iv, int length) {
        encrypt(payload, payloadIndex, out, outIndex, sessionKey, iv, 0, length);
    }

    /**
     * <p>Encrypt the payload with the session key.
     *
     * @param iv must be 16 bytes
     * @param length must be a multiple of 16
     */
    @Override
    public void encrypt(byte[] payload, int payloadIndex, byte[] out, int outIndex, SessionKey sessionKey, byte[] iv, int ivOffset, int length) {
        if (payload == null) throw new NullPointerException("invalid args to aes - payload");
        if (out == null) throw new NullPointerException("invalid args to aes - out");
        if (sessionKey == null) throw new NullPointerException("invalid args to aes - sessionKey");
        if (iv == null) throw new NullPointerException("invalid args to aes - iv");
        if (payload.length < payloadIndex + length) throw new IllegalArgumentException("Payload is too short");
        if (out.length < outIndex + length) throw new IllegalArgumentException("Output is too short");
        if (length <= 0) throw new IllegalArgumentException("Length is too small");
        if (length % 16 != 0) throw new IllegalArgumentException("Only lengths mod 16 are supported here");

        if (USE_SYSTEM_AES && length >= MIN_SYSTEM_AES_LENGTH) {
            Cipher cipher = null;
            try {
                SecretKeySpec key = getKeySpec(sessionKey);
                IvParameterSpec ivps = new IvParameterSpec(iv, ivOffset, 16);
                cipher = acquire();
                cipher.init(Cipher.ENCRYPT_MODE, key, ivps, _context.random());
                cipher.doFinal(payload, payloadIndex, length, out, outIndex);
                return;
            } catch (GeneralSecurityException gse) {
                // No trace: the frames are the JCE call we just made, and the provider's
                // own words say why it refused.
                if (_log.shouldWarn())
                    _log.warn("Encrypting with the JCE provider failed -> Using the built-in code" +
                              Log.errorWords(gse));
            } finally {
                // Release on every exit: a Cipher dropped on an exception is
                // re-created by the next acquire(), a provider lookup and a key
                // schedule per call. The length is guarded mod 16 above, so a
                // throw here comes from the provider, not from the caller's
                // length - see the decrypt() path for the routine version.
                if (cipher != null)
                    release(cipher);
            }
        }

        DataHelper.xor(iv, ivOffset, payload, payloadIndex, out, outIndex, 16);
        encryptBlock(out, outIndex, sessionKey, out, outIndex);
        for (int x = 16; x < length; x += 16) {
            int off = outIndex + x;
            DataHelper.xor(out, off - 16, payload, payloadIndex + x, out, off, 16);
            encryptBlock(out, off, sessionKey, out, off);
        }
    }

    /**
     * <p>Decrypt the payload with the session key.
     *
     * @param iv 16 bytes
     * @param length must be a multiple of 16 (will overrun to next mod 16 if not)
     */
    @Override
    public void decrypt(byte[] payload, int payloadIndex, byte[] out, int outIndex, SessionKey sessionKey, byte[] iv, int length) {
        decrypt(payload, payloadIndex, out, outIndex, sessionKey, iv, 0, length);
    }

    /**
     * <p>Decrypt the payload with the session key.
     *
     * @param iv 16 bytes starting at ivOffset
     * @param length must be a multiple of 16 (will overrun to next mod 16 if not)
     */
    @Override
    public void decrypt(byte[] payload, int payloadIndex, byte[] out, int outIndex, SessionKey sessionKey, byte[] iv, int ivOffset, int length) {
        if ((iv == null) || (payload == null) || (payload.length <= 0) || (sessionKey == null)) throw new IllegalArgumentException("Bad setup");
        else if (out == null) throw new IllegalArgumentException("Out is null");
        else if (out.length - outIndex < length) throw new IllegalArgumentException("Out is too small (out.length=" + out.length + " outIndex=" + outIndex + " length=" + length);

        if (USE_SYSTEM_AES && length >= MIN_SYSTEM_AES_LENGTH) {
            Cipher cipher = null;
            try {
                SecretKeySpec key = getKeySpec(sessionKey);
                IvParameterSpec ivps = new IvParameterSpec(iv, ivOffset, 16);
                cipher = acquire();
                cipher.init(Cipher.DECRYPT_MODE, key, ivps, _context.random());
                cipher.doFinal(payload, payloadIndex, length, out, outIndex);
                return;
            } catch (GeneralSecurityException gse) {
                // decrypt() accepts a length that is not a multiple of 16 and
                // doFinal() rejects that, so this path is routine rather than
                // exceptional. Keep the provider's words visible but drop the
                // throwable - capturing a stack trace per call is the amplifiable part.
                if (_log.shouldWarn())
                    _log.warn("Decrypting with the JCE provider failed -> Using the built-in code" +
                              Log.errorWords(gse));
            } finally {
                if (cipher != null)
                    release(cipher);
            }
        }

        int numblock = length / 16;
        if (length % 16 != 0) {
            // may not work, it will overrun payload length and could AIOOBE
            numblock++;
            // No throwable here: a non-aligned length is a caller property, not a
            // fault, and capturing a stack trace per call is the costly part.
            if (_log.shouldWarn()) _log.warn("Not %16 " + length);
        }

        byte[] prev = SimpleByteCache.acquire(16);
        byte[] cur = SimpleByteCache.acquire(16);
        System.arraycopy(iv, ivOffset, prev, 0, 16);

        for (int x = 0; x < numblock; x++) {
            System.arraycopy(payload, payloadIndex, cur, 0, 16);
            decryptBlock(payload, payloadIndex, sessionKey, out, outIndex);
            payloadIndex += 16;
            for (int i = 0; i < 16; i++) {
                out[outIndex++] ^= prev[i];
            }
            iv = prev; // just use IV to switch 'em around
            prev = cur;
            cur = iv;
        }

        SimpleByteCache.release(prev);
        SimpleByteCache.release(cur);
    }

    /**
     * <p>Encrypt exactly 16 bytes using the session key.
     *
     * @param payload plaintext data, 16 bytes starting at inIndex
     * @param sessionKey private session key
     * @param out out parameter, 16 bytes starting at outIndex
     */
    @Override
    public final void encryptBlock(byte[] payload, int inIndex, SessionKey sessionKey, byte[] out, int outIndex) {
        Object pkey = sessionKey.getPreparedKey();
        if (pkey == null) {
            try {
                pkey = CryptixRijndael_Algorithm.makeKey(sessionKey.getData(), 16);
                sessionKey.setPreparedKey(pkey);
            } catch (InvalidKeyException ike) {
                _log.log(Log.CRIT, "Invalid key", ike);
                throw new IllegalArgumentException("invalid key?  " + ike.getMessage());
            }
        }

        CryptixRijndael_Algorithm.blockEncrypt(payload, out, inIndex, outIndex, pkey);
    }

    /**
     * <p>Decrypt exactly 16 bytes of data with the session key provided.
     *
     * @param payload encrypted data, 16 bytes starting at inIndex
     * @param sessionKey private session key
     * @param rv out parameter, 16 bytes starting at outIndex
     */
    @Override
    public final void decryptBlock(byte[] payload, int inIndex, SessionKey sessionKey, byte[] rv, int outIndex) {
        //                                       + " outIndex="+outIndex);
        Object pkey = sessionKey.getPreparedKey();
        if (pkey == null) {
            try {
                pkey = CryptixRijndael_Algorithm.makeKey(sessionKey.getData(), 16);
                sessionKey.setPreparedKey(pkey);
            } catch (InvalidKeyException ike) {
                _log.log(Log.CRIT, "Invalid key", ike);
                throw new IllegalArgumentException("Invalid key?  " + ike.getMessage());
            }
        }

        CryptixRijndael_Algorithm.blockDecrypt(payload, rv, inIndex, outIndex, pkey);
    }

    /**
     * <p>Get (or build and remember) the {@link SecretKeySpec} for a session
     * key. Package-visible so the unit tests can verify reuse, longevity
     * across sessions and the size bound.
     * <p>
     * The hit path is lock-free: a {@link ConcurrentHashMap} lookup only. The
     * miss path takes {@code synchronized(_keySpecs)} - that is the only place
     * the {@link #KEY_SPEC_CACHE_SIZE} bound is enforced, by evicting the
     * eldest entry in insertion order.
     *
     * @param sessionKey the session key (value-equality, may be a fresh object
     *                   each call carrying the same bytes as a cached one)
     * @return a spec reusing the key's internal byte array; never null
     * @since 0.9.71+
     */
    SecretKeySpec getKeySpec(SessionKey sessionKey) {
        SecretKeySpec rv = _keySpecReads.get(sessionKey);
        if (rv != null)
            return rv;
        synchronized (_keySpecs) {
            rv = _keySpecs.get(sessionKey);
            if (rv != null)
                return rv;
            rv = new SecretKeySpec(sessionKey.getData(), "AES");
            if (_keySpecs.size() >= KEY_SPEC_CACHE_SIZE) {
                Map.Entry<SessionKey, SecretKeySpec> eldest = _keySpecs.entrySet().iterator().next();
                _keySpecs.remove(eldest.getKey());
                _keySpecReads.remove(eldest.getKey());
            }
            _keySpecs.put(sessionKey, rv);
            _keySpecReads.put(sessionKey, rv);
            return rv;
        }
    }

    /**
     * <p>Obtain a Cipher from the cache, or create a new one if empty.
     *
     * @return cached or new
     * @since 0.9.49
     */
    private Cipher acquire() {
        Cipher rv = _ciphers.poll();
        if (rv == null) {
            try {
                rv = Cipher.getInstance("AES/CBC/NoPadding");
            } catch (GeneralSecurityException e) {
                throw new UnsupportedOperationException("AES/CBC/NoPadding", e);
            }
        }
        return rv;
    }

    /**
     * <p>Return the Cipher to the cache without scrubbing it first.
     * <p>
     * The pooled Cipher keeps the round keys of the operation that just
     * finished. Re-initializing it with a zero key was dropped because
     * {@link Cipher#init} at the next acquire overwrites the schedule anyway,
     * and the extra key schedule is pure overhead. It protected nothing either:
     * the live key bytes are already resident for the life of the
     * {@link SessionKey} in the {@link #_keySpecReads} memo and in
     * {@link SessionKey#getPreparedKey} on the legacy Cryptix path.
     *
     * @param cipher the Cipher to return to the cache
     * @since 0.9.49
     */
    private void release(Cipher cipher) {
        if (CACHE) {
            _ciphers.offer(cipher);
        }
    }

    /**
     * <p>Test results 10K timing runs.
     * July 2011 eeepc.
     * Not worth enabling System version.
     * And we can't get rid of Cryptix because AES-256 is unavailable
     * in several JVMs.
     * Make USE_SYSTEM_AES above non-final to run this.
     * You also must comment out the length check in {@link #encrypt()} and decrypt() above.
     * <pre>
     *  JVM	Cryptix (ms)	System (ms)
     *  Sun	 8662		n/a
     *  OpenJDK	 8616		  8510
     *  Harmony	14732		 16986
     *  JamVM	50013		761494 (!)
     *  gij	51130		761693 (!)
     *  jrockit	 9780		n/a
     * </pre>
     * <p>
     * Speed ups with AES-NI:
     * May 2014 AMD Hexcore 100K runs (1024 bytes):
     * <pre>
     *  JVM		Cryptix (ms)	System (ms)
     *  OpenJDK 6	3314		  5030
     *  OpenJDK 7	3285		  2476
     * </pre>
     * <p>
     * Cryptix is faster for data smaller than 704 bytes.
     */
}

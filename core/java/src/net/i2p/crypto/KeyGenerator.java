package net.i2p.crypto;

/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't  make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import com.southernstorm.noise.crypto.x25519.Curve25519;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.ProviderException;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.EllipticCurve;
import java.security.spec.RSAKeyGenParameterSpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import net.i2p.I2PAppContext;
import net.i2p.crypto.eddsa.EdDSAPrivateKey;
import net.i2p.crypto.eddsa.EdDSAPublicKey;
import net.i2p.crypto.eddsa.RedKeyPairGenerator;
import net.i2p.crypto.eddsa.spec.EdDSAPublicKeySpec;
import net.i2p.crypto.provider.I2PProvider;
import net.i2p.data.Hash;
import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;
import net.i2p.data.SessionKey;
import net.i2p.data.Signature;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.SimpleDataStructure;
import net.i2p.util.Log;
import net.i2p.util.NativeBigInteger;
import net.i2p.util.RandomSource;
import net.i2p.util.SystemVersion;

/**
 * <p>Comprehensive key generation facility for I2P cryptographic operations.
 * <p>
 * This class provides methods to generate various types of cryptographic keys
 * used throughout the I2P network, including:
 * <ul>
 * <li>Asymmetric key pairs (ElGamal, DSA, ECDSA, EdDSA, RSA)</li>
 * <li>Symmetric session keys (AES)</li>
 * <li>Key derivation and conversion utilities</li>
 * </ul>
 * <p>Supports both legacy algorithms (DSA, ElGamal) and modern
 * cryptographic schemes (EdDSA, ECDSA) with configurable parameters
 * for security and performance optimization.</p>
 *
 * @since 0.8.0
 */
public final class KeyGenerator {
    /** <p>Supplies the random used to generate keys. */
    private final I2PAppContext _context;

    static {
        I2PProvider.addProvider();
    }

    /**
     * <p>Create a new KeyGenerator.
     * @param context the I2P app context
     */
    public KeyGenerator(I2PAppContext context) {
        _context = context;
    }

    /**
     * <p>The global KeyGenerator instance.
     *
     * @return The global instance.
     */
    public static KeyGenerator getInstance() {
        return I2PAppContext.getGlobalContext().keyGenerator();
    }

    /**
     * <p>Generate a private 256 bit session key.
     *
     * @return session key
     */
    public SessionKey generateSessionKey() {
        // 256bit random # as a session key
        SessionKey key = new SessionKey();
        byte[] data = new byte[SessionKey.KEYSIZE_BYTES];
        _context.random().nextBytes(data);
        key.setData(data);
        return key;
    }

    /** <p>New rounds (1M) - OWASP compliant. */
    private static final int PBE_ROUNDS = 1000000;
    /** <p>Legacy rounds (1K) - for migration. */
    private static final int PBE_ROUNDS_LEGACY = 1000;

    /**
     * <p>PBE the passphrase with the salt.
     * Warning - SLOW.
     *
     * @param salt the random salt; only the first 16 bytes are mixed in
     * @param passphrase the password bytes stretched into the session key
     * @return the session key
     * @since 0.7.1
     */
    public SessionKey generateSessionKey(byte[] salt, byte[] passphrase) {
        return generateSessionKey(salt, passphrase, PBE_ROUNDS);
    }

    /**
     * <p>PBE the passphrase with the salt using specified rounds.
     * Warning - SLOW.
     *
     * @param salt 16 bytes
     * @param passphrase the password bytes, appended whole after the 16-byte salt prefix
     * @param rounds iteration count (1000 for legacy, 1000000 for current)
     * @return derived key
     */
    public SessionKey generateSessionKey(byte[] salt, byte[] passphrase, int rounds) {
        byte[] salted = new byte[16 + passphrase.length];
        System.arraycopy(salt, 0, salted, 0, Math.min(salt.length, 16));
        System.arraycopy(passphrase, 0, salted, 16, passphrase.length);
        byte[] h = _context.sha().calculateHash(salted).getData();
        for (int i = 1; i < rounds; i++) _context.sha().calculateHash(h, 0, Hash.HASH_LENGTH, h, 0);
        return new SessionKey(h);
    }

    /**
     * <p>Get current rounds for new encryptions.
     *
     * @return 1000000
     */
    public int getPBERT() { return PBE_ROUNDS; }

    /**
     * <p>Get legacy rounds for migration.
     *
     * @return 1000
     */
    public int getPBERTLegacy() { return PBE_ROUNDS_LEGACY; }

    /** <p>Standard exponent size. */
    private static final int PUBKEY_EXPONENT_SIZE_FULL = 2048;

    /**
     * <p>Short exponent size, considered safe for use with Oakley primes.
     * Per "On Diffie-Hellman Key Agreement with Short Exponents" - van Oorschot, Weiner
     * at EuroCrypt 96, and crypto++'s <a href="https://web.archive.org/web/20080513022259/http://www.eskimo.com/~weidai/benchmarks.html">benchmarks</a>
     * Also, "Koshiba &amp; Kurosawa: Short Exponent Diffie-Hellman Problems" (PKC 2004, LNCS 2947, pp. 173-186)
     * apparently supports this, according to
     * <a href="https://groups.google.com/group/sci.crypt/browse_thread/thread/1855a5efa7416677/339fa2f945cc9ba0#339fa2f945cc9ba0">sci.crypt discussion</a>
     */
    private static final int PUBKEY_EXPONENT_SIZE_SHORT = 226;

    /**
     * <p>Use long ElGamal exponents unless the CPU is slow.
     *
     * @since 0.9.8
     */
    private static final boolean DEFAULT_USE_LONG_EXPONENT = !SystemVersion.isSlow();

    /** <p>Property asking for a 2048-bit ElGamal key. */
    private static final String PROP_LONG_EXPONENT = "crypto.elGamal.useLongKey";

    /**
     * <p>Whether to use a long (2048-bit) ElGamal exponent.
     *
     * @return true if using long exponent
     * @since 0.9.8
     */
    public boolean useLongElGamalExponent() {
        return _context.getProperty(PROP_LONG_EXPONENT, DEFAULT_USE_LONG_EXPONENT);
    }

    /**
     * <p>Size of the ElGamal exponent in bits.
     *
     * @return the size in bits
     * @since 0.9.8
     */
    public int getElGamalExponentSize() {
        return useLongElGamalExponent() ? PUBKEY_EXPONENT_SIZE_FULL : PUBKEY_EXPONENT_SIZE_SHORT;
    }

    /**
     * <p>ElGamal only.
     * Generate a pair of keys, where index 0 is a PublicKey, and
     * index 1 is a PrivateKey.
     *
     * @return pair of keys
     */
    public Object[] generatePKIKeypair() {
        return generatePKIKeys();
    }

    /**
     * <p>ElGamal only.
     * Same as {@link #generatePKIKeypair()} but different return type.
     *
     * @return pair of keys
     * @since 0.8.7
     */
    public SimpleDataStructure[] generatePKIKeys() {
        BigInteger a = new NativeBigInteger(getElGamalExponentSize(), _context.random());
        BigInteger aalpha = CryptoConstants.elgg.modPowCT(a, CryptoConstants.elgp);

        SimpleDataStructure[] keys = new SimpleDataStructure[2];

        // bigInteger.toByteArray returns SIGNED integers, but since they'return positive,
        // signed two's complement is the same as unsigned

        try {
            PublicKey pub = new PublicKey(SigUtil.rectify(aalpha, PublicKey.KEYSIZE_BYTES));
            keys[0] = pub;
            keys[1] = new PrivateKey(EncType.ELGAMAL_2048, SigUtil.rectify(a, PrivateKey.KEYSIZE_BYTES), pub);
        } catch (InvalidKeyException ike) {
            throw new IllegalArgumentException(ike);
        }

        return keys;
    }

    /**
     * <p>Supports EncTypes.
     *
     * @param type the encryption type
     * @return the key pair
     * @since 0.9.38
     */
    public KeyPair generatePKIKeys(EncType type) {
        PublicKey pub;
        PrivateKey priv;
        switch (type) {
            case ELGAMAL_2048:
                SimpleDataStructure[] keys = generatePKIKeys();
                pub = (PublicKey) keys[0];
                priv = (PrivateKey) keys[1];
                break;

            case ECIES_X25519:
            case MLKEM512_X25519:
            case MLKEM768_X25519:
            case MLKEM1024_X25519:
                byte[] bpriv = new byte[32];
                do {
                    _context.random().nextBytes(bpriv);
                    // little endian, loop if too small
                    // worth doing?
                } while (bpriv[31] == 0);
                byte[] bpub = new byte[32];
                Curve25519.eval(bpub, 0, bpriv, null);
                pub = new PublicKey(type, bpub);
                priv = new PrivateKey(type, bpriv, pub);
                break;

            default:
                throw new IllegalArgumentException("Unsupported algorithm");
        }
        return new KeyPair(pub, priv);
    }

    /**
     * <p>Convert a PrivateKey to its corresponding PublicKey.
     * As of 0.9.38, supports EncTypes.
     *
     * @param priv PrivateKey object
     * @return the corresponding PublicKey object
     * @throws IllegalArgumentException on bad key
     */
    public static PublicKey getPublicKey(PrivateKey priv) {
        EncType type = priv.getType();
        byte[] data;
        switch (type) {
            case ELGAMAL_2048:
                BigInteger a = new NativeBigInteger(1, priv.toByteArray());
                BigInteger aalpha = CryptoConstants.elgg.modPowCT(a, CryptoConstants.elgp);
                try {
                    data = SigUtil.rectify(aalpha, PublicKey.KEYSIZE_BYTES);
                } catch (InvalidKeyException ike) {
                    throw new IllegalArgumentException(ike);
                }
                break;

            case ECIES_X25519:
            case MLKEM512_X25519:
            case MLKEM768_X25519:
            case MLKEM1024_X25519:
                data = new byte[32];
                Curve25519.eval(data, 0, priv.getData(), null);
                break;

            default:
                throw new IllegalArgumentException("Unsupported algorithm");
        }
        PublicKey pub = new PublicKey(type, data);
        return pub;
    }

    /**
     * <p>Generate a pair of DSA keys, where index 0 is a SigningPublicKey, and
     * index 1 is a SigningPrivateKey.
     * DSA-SHA1 only.
     *
     * @return pair of keys
     */
    public Object[] generateSigningKeypair() {
        return generateSigningKeys();
    }

    /**
     * <p>DSA-SHA1 only.
     * <p>
     * Same as above but different return type.
     *
     * @return pair of keys
     * @since 0.8.7
     */
    public SimpleDataStructure[] generateSigningKeys() {
        SimpleDataStructure[] keys = new SimpleDataStructure[2];
        BigInteger x = null;

        // make sure the random key is less than the DSA q and greater than zero
        do {
            x = new NativeBigInteger(160, _context.random());
        } while (x.compareTo(CryptoConstants.dsaq) >= 0 || x.equals(BigInteger.ZERO));

        BigInteger y = CryptoConstants.dsag.modPowCT(x, CryptoConstants.dsap);
        keys[0] = new SigningPublicKey();
        keys[1] = new SigningPrivateKey();
        try {
            keys[0].setData(SigUtil.rectify(y, SigningPublicKey.KEYSIZE_BYTES));
            keys[1].setData(SigUtil.rectify(x, SigningPrivateKey.KEYSIZE_BYTES));
        } catch (InvalidKeyException ike) {
            throw new IllegalStateException(ike);
        }
        return keys;
    }

    /**
     * <p>Generic signature type, supports DSA, RSA, ECDSA, EdDSA.
     *
     * @param type the signature type
     * @return the key pair
     * @throws GeneralSecurityException if key generation fails
     * @since 0.9.9
     */
    public SimpleDataStructure[] generateSigningKeys(SigType type) throws GeneralSecurityException {
        if (type == SigType.DSA_SHA1) return generateSigningKeys();
        java.security.KeyPair kp;
        if (type.getBaseAlgorithm() == SigAlgo.EdDSA) {
            net.i2p.crypto.eddsa.KeyPairGenerator kpg;
            if (type == SigType.RedDSA_SHA512_Ed25519) kpg = new RedKeyPairGenerator();
            else kpg = new net.i2p.crypto.eddsa.KeyPairGenerator();
            kpg.initialize(type.getParams(), _context.random());
            kp = kpg.generateKeyPair();
        } else {
            KeyPairGenerator kpg =
                    KeyPairGenerator.getInstance(type.getBaseAlgorithm().getName());
            try {
                kpg.initialize(type.getParams(), _context.random());
                kp = kpg.generateKeyPair();
            } catch (ProviderException pe) {
                // java.security.ProviderException: sun.security.pkcs11.wrapper.PKCS11Exception:
                // CKR_DOMAIN_PARAMS_INVALID
                // This is a RuntimeException, thx Sun
                // Fails for P-192 only, on Ubuntu
                Log log = _context.logManager().getLog(KeyGenerator.class);
                String pname = kpg.getProvider().getName();
                if ("BC".equals(pname)) {
                    if (log.shouldWarn())
                        log.warn("Building an EC key pair with BC failed -> Giving up on the curve" +
                                 "\n* Curve: " + type + Log.errorWords(pe));
                    throw new GeneralSecurityException("BC KPG for " + type, pe);
                }
                if (!ECConstants.isBCAvailable())
                    throw new GeneralSecurityException(pname + " KPG failed for " + type, pe);
                if (log.shouldWarn()) log.warn(pname + " KPG failed for " + type + ", trying BC" /*, pe */);
                try {
                    kpg = KeyPairGenerator.getInstance(type.getBaseAlgorithm().getName(), "BC");
                    kpg.initialize(type.getParams(), _context.random());
                    kp = kpg.generateKeyPair();
                } catch (ProviderException pe2) {
                    if (log.shouldWarn())
                        log.warn("Building an EC key pair with BC failed too -> Rethrowing the first error" +
                                 "\n* Curve: " + type + Log.errorWords(pe2));
                    // throw original exception
                    throw new GeneralSecurityException(pname + " KPG for " + type, pe);
                } catch (GeneralSecurityException gse) {
                    if (log.shouldWarn())
                        log.warn("Building an EC key pair with BC failed too -> Rethrowing the first error" +
                                 "\n* Curve: " + type + Log.errorWords(gse));
                    // throw original exception
                    throw new GeneralSecurityException(pname + " KPG for " + type, pe);
                }
            }
        }
        java.security.PublicKey pubkey = kp.getPublic();
        java.security.PrivateKey privkey = kp.getPrivate();

        SimpleDataStructure[] keys = new SimpleDataStructure[2];
        keys[0] = SigUtil.fromJavaKey(pubkey, type);
        keys[1] = SigUtil.fromJavaKey(privkey, type);
        return keys;
    }

    /**
     * <p>Convert a SigningPrivateKey to a SigningPublicKey.
     * As of 0.9.16, supports all key types.
     *
     * @param priv a SigningPrivateKey object
     * @return a SigningPublicKey object
     * @throws IllegalArgumentException on bad key or unknown type
     */
    @SuppressWarnings("deprecation")  // EC case below, see note there
    public static SigningPublicKey getSigningPublicKey(SigningPrivateKey priv) {
        SigType type = priv.getType();
        if (type == null) throw new IllegalArgumentException("Unknown type");
        try {
            switch (type.getBaseAlgorithm()) {
                case DSA:
                    BigInteger x = new NativeBigInteger(1, priv.toByteArray());
                    BigInteger y = CryptoConstants.dsag.modPowCT(x, CryptoConstants.dsap);
                    SigningPublicKey pub = new SigningPublicKey();
                    pub.setData(SigUtil.rectify(y, SigningPublicKey.KEYSIZE_BYTES));
                    return pub;

                case EC:
                    ECPrivateKey ecpriv = SigUtil.toJavaECKey(priv);
                    BigInteger s = ecpriv.getS();
                    ECParameterSpec spec = (ECParameterSpec) type.getParams();
                    EllipticCurve curve = spec.getCurve();
                    ECPoint g = spec.getGenerator();
                    // ECUtil.scalarMult is variable-time (see its deprecation
                    // note, suppressed on the method above); delegating to the
                    // JDK's sunEC would need PrivateKey.getPublic(), which is
                    // Java 15+. Keygen-time only, kept for the Java 8 floor.
                    ECPoint w = ECUtil.scalarMult(g, s, curve);
                    ECPublicKeySpec ecks = new ECPublicKeySpec(w, ecpriv.getParams());
                    KeyFactory eckf = KeyFactory.getInstance("EC");
                    ECPublicKey ecpub = (ECPublicKey) eckf.generatePublic(ecks);
                    return SigUtil.fromJavaKey(ecpub, type);

                case RSA:
                    RSAPrivateKey rsapriv = SigUtil.toJavaRSAKey(priv);
                    BigInteger exp = ((RSAKeyGenParameterSpec) type.getParams()).getPublicExponent();
                    RSAPublicKeySpec rsaks = new RSAPublicKeySpec(rsapriv.getModulus(), exp);
                    KeyFactory rsakf = KeyFactory.getInstance("RSA");
                    RSAPublicKey rsapub = (RSAPublicKey) rsakf.generatePublic(rsaks);
                    return SigUtil.fromJavaKey(rsapub, type);

                case EdDSA:
                    EdDSAPrivateKey epriv = SigUtil.toJavaEdDSAKey(priv);
                    EdDSAPublicKey epub = new EdDSAPublicKey(new EdDSAPublicKeySpec(epriv.getA(), epriv.getParams()));
                    return SigUtil.fromJavaKey(epub, type);

                default:
                    throw new IllegalArgumentException("Unsupported algorithm");
            }
        } catch (GeneralSecurityException gse) {
            throw new IllegalArgumentException("Conversion failed", gse);
        }
    }

    /**
     * <p>Usage: KeyGenerator [sigtype...].
     * @param args command line arguments
     */
    public static void main(String[] args) {
        try {
            main2(args);
        } catch (RuntimeException e) {
            e.printStackTrace();
        }
    }

    /**
     * <p>Usage: KeyGenerator [sigtype...].
     *
     * @param args signature type names to generate keys for, or none for the default set
     */
    private static void main2(String[] args) {
        RandomSource.getInstance().nextBoolean();
        try {
            Thread.sleep(1000);
        } catch (InterruptedException ie) {
            // interrupted during warmup
        }
        int runs = 200; // warmup
        Collection<SigType> toTest;
        if (args.length > 0) {
            toTest = new ArrayList<>();
            for (int i = 0; i < args.length; i++) {
                SigType type = SigType.parseSigType(args[i]);
                if (type != null) toTest.add(type);
                else System.out.println("Unknown type: " + args[i]);
            }
            if (toTest.isEmpty()) {
                System.out.println("No types to test");
                return;
            }
        } else {
            toTest = Arrays.asList(SigType.values());
        }
        for (int j = 0; j < 2; j++) {
            for (SigType type : toTest) {
                if (!type.isAvailable()) {
                    System.out.println("Skipping unavailable: " + type);
                    continue;
                }
                try {
                    System.out.println("Testing " + type);
                    testSig(type, runs);
                } catch (GeneralSecurityException e) {
                    System.out.println("Error testing " + type);
                    e.printStackTrace();
                }
            }
            runs = 1000;
        }
    }

    /**
     * <p>Times signing and verifying with one type.
     *
     * @param type the signature type to test
     * @param runs how many signatures to make
     * @throws GeneralSecurityException if the type is unusable
     */
    private static void testSig(SigType type, int runs) throws GeneralSecurityException {
        byte[] src = new byte[512];
        double gtime = 0;
        long stime = 0;
        long vtime = 0;
        SimpleDataStructure[] keys = null;
        long st = System.nanoTime();
        // RSA super slow, limit to 5
        int genruns = (type.getBaseAlgorithm() == SigAlgo.RSA) ? Math.min(runs, 5) : runs;
        for (int i = 0; i < genruns; i++) {
            keys = KeyGenerator.getInstance().generateSigningKeys(type);
        }
        long en = System.nanoTime();
        gtime = ((en - st) / (1000 * 1000d)) / genruns;
        System.out.println(type + " key gen " + genruns + " times: " + gtime + " ms each");
        SigningPublicKey pubkey = (SigningPublicKey) keys[0];
        SigningPrivateKey privkey = (SigningPrivateKey) keys[1];
        SigningPublicKey pubkey2 = getSigningPublicKey(privkey);
        if (pubkey.equals(pubkey2)) System.out.println(type + " private-to-public test PASSED");
        else System.out.println(type + " private-to-public test FAILED");

        MessageDigest md = type.getDigestInstance();
        for (int i = 0; i < runs; i++) {
            RandomSource.getInstance().nextBytes(src);
            md.update(src);
            byte[] sha = md.digest();
            SimpleDataStructure hash = type.getHashInstance();
            hash.setData(sha);
            long start = System.nanoTime();
            Signature sig = DSAEngine.getInstance().sign(src, privkey);
            Signature sig2 = DSAEngine.getInstance().sign(hash, privkey);
            if (sig == null) throw new GeneralSecurityException("signature generation failed");
            if (sig2 == null) throw new GeneralSecurityException("signature generation (H) failed");
            long mid = System.nanoTime();
            boolean ok = DSAEngine.getInstance().verifySignature(sig, src, pubkey);
            boolean ok2 = DSAEngine.getInstance().verifySignature(sig2, hash, pubkey);
            long end = System.nanoTime();
            stime += mid - start;
            vtime += end - mid;
            if (!ok) throw new GeneralSecurityException(type + " V(S(data)) fail on run " + i);
            if (!ok2) throw new GeneralSecurityException(type + " V(S(H(data))) fail on run" + i);
        }
        stime /= 1000 * 1000;
        vtime /= 1000 * 1000;
        // we do two of each per run above
        int runs2 = runs * 2;
        System.out.println(type + " sign/verify " + runs + " times: " + (vtime + stime) + " ms = "
                + (((double) stime) / runs2) + " each sign, " + (((double) vtime) / runs2) + " each verify, "
                + (((double) (stime + vtime)) / runs2) + " s+v");
    }
}

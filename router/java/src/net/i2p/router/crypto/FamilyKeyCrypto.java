package net.i2p.router.crypto;

import java.io.File;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.I2PAppContext;
import net.i2p.crypto.CertUtil;
import net.i2p.crypto.KeyStoreUtil;
import net.i2p.crypto.SigType;
import net.i2p.crypto.SigUtil;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.Signature;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.RouterContext;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.FileSuffixFilter;
import net.i2p.util.Log;
import net.i2p.util.SecureDirectory;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Utilities for creating, storing, retrieving the signing keys for
 * the netdb family feature.
 *
 * @since 0.9.24
 */
public class FamilyKeyCrypto {

    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for the family certificates. */
    private final Log _log;
    /** <p>The verified family members, by hash. */
    private final Map<Hash, Verified> _verified;
    /** <p>The family signing keys, by family name. */
    private final Map<String, SigningPublicKey> _knownKeys;
    /** <p>The failed verifications, by hash. */
    private final Map<Hash, Result> _negativeCache;
    /** <p>The hashes of our own family members. */
    private final Set<Hash> _ourFamily;
    /** <p>The family name we serve. */
    private final String _fname;
    /** <p>Our family signing private key. */
    private final SigningPrivateKey _privkey;
    /** <p>Our family signing public key. */
    private final SigningPublicKey _pubkey;
    /** <p>Consecutive certificate operation failures. */
    private final AtomicInteger _failCount = new AtomicInteger();
    /** <p>Property key for keystore password. */

    public static final String PROP_KEYSTORE_PASSWORD = "netdb.family.keystorePassword";
    /** <p>Property key for family name. */
    public static final String PROP_FAMILY_NAME = "netdb.family.name";
    /** <p>Property key for key password. */
    public static final String PROP_KEY_PASSWORD = "netdb.family.keyPassword";
    /** <p>Certificate file suffix. */
    public static final String CERT_SUFFIX = ".crt";
    /** <p>CRL file suffix. */
    public static final String CRL_SUFFIX = ".crl";
    /** <p>Keystore file prefix. */
    public static final String KEYSTORE_PREFIX = "family-";
    /** <p>Keystore file suffix. */
    public static final String KEYSTORE_SUFFIX = ".ks";
    /** <p>Common name suffix. */
    public static final String CN_SUFFIX = ".family.i2p.net";
    /** <p>Default time a family certificate stays valid. */
    private static final int DEFAULT_KEY_VALID_DAYS = 3652;  // 10 years
    /**
     * <p>Default algorithm for the family keys. RSA is excluded because
     * its signature would exceed the 255 character limit for a family
     * tag, and EdDSA because the keystore cannot encode or decode it.
     */
    private static final String DEFAULT_KEY_ALGORITHM = SigType.ECDSA_SHA256_P256.isAvailable() ? "EC" : "DSA";
    /** <p>Default family key size, in bits. */
    private static final int DEFAULT_KEY_SIZE = SigType.ECDSA_SHA256_P256.isAvailable() ? 256 : 1024;
    /** <p>Directory holding the family certificates. */
    private static final String CERT_DIR = "certificates/family";
    /** <p>Directory holding the revocation lists. */
    private static final String CRL_DIR = "crls";
    /** <p>Option key for family name. */
    public static final String OPT_NAME = "family";
    /** <p>Option key for family signature. */
    public static final String OPT_SIG = "family.sig";
    /** <p>Option key for family certificate. */
    public static final String OPT_KEY = "family.key";

    /**
     * <p>For signing and verification.
     * <p>
     * If the context property {@code netdb.family.name} is set, this can be used for signing,
     * else only for verification.
     *
     * @param context the router context supplying the family name property and certificate directory
     * @throws GeneralSecurityException if the configured family name is illegal or escapes the certificate directory
     */
    public FamilyKeyCrypto(RouterContext context) throws GeneralSecurityException {
        _context = context;
        _log = _context.logManager().getLog(FamilyKeyCrypto.class);
        _fname = _context.getProperty(PROP_FAMILY_NAME);
        if (_fname != null) {
            if (_fname.contains("/") || _fname.contains("\\") ||
                _fname.contains("..") || (new File(_fname)).isAbsolute() ||
                _fname.length() <= 0)
                throw new GeneralSecurityException("Illegal family name: " + _fname);
            // Normalize the family name to prevent traversal
            try {
                File test = new File(new File(_context.getConfigDir(), "certificates"), _fname);
                String canonical = test.getCanonicalPath();
                String base = _context.getConfigDir().getCanonicalPath();
                if (!canonical.startsWith(base + File.separator))
                    throw new GeneralSecurityException("Illegal family name: " + _fname);
            } catch (IOException ioe) {
                throw new GeneralSecurityException("IO error: " + ioe);
            }
        }
        _privkey = (_fname != null) ? initialize() : null;
        _pubkey = (_privkey != null) ? _privkey.toPublic() : null;
        _verified = new ConcurrentHashMap<>(16);
        _negativeCache = new ConcurrentHashMap<>(4);
        _ourFamily = (_privkey != null) ? new ConcurrentHashSet<>(4) : Collections.<Hash>emptySet();
        _knownKeys = new HashMap<>(8);
        loadCerts();
        // Schedule periodic cache cleanup (every hour) to prevent unbounded growth
        _context.simpleTimer2().addEvent(new SimpleTimer2.TimedEvent(_context.simpleTimer2()) {
            /** <p>Cleans up negative cache and reschedules. */
            @Override
            public void timeReached() {
                cleanup();
                schedule(60 * 60 * 1000);
            }
        }, 60 * 60 * 1000);
    }

    /**
     * <p>Create (if necessary) and load the key store, then run.
     *
     * @return the family's private key, read from the key store
     * @throws GeneralSecurityException if the key store cannot be opened or the key is missing
     */
    private SigningPrivateKey initialize() throws GeneralSecurityException {
        File keyStore = _context.keystoreFile(KEYSTORE_PREFIX + _fname + KEYSTORE_SUFFIX);
        verifyKeyStore(keyStore);
        return getPrivKey(keyStore);
    }

    /**
     * <p>Bound on the positive verification cache, in entries. One entry per router
     * whose family signature we have checked, each holding two strings, so the
     * map has to be bounded the same way the negative cache is. Clearing it only
     * costs a re-verification on the next lookup, so the bound is enforced by a
     * clear rather than by an eviction policy.
     * @since 0.9.72+
     */
    static final int MAX_VERIFIED = 4096;

    /**
     * <p>Clears the caches.
     */
    public void shutdown() {
        _verified.clear();
        _negativeCache.clear();
    }

    /**
     * <p>Run the periodic cache maintenance.
     * The negative cache is cleared outright, since a miss simply re-checks the
     * router. The positive cache is only cleared once it passes its bound -
     * dropping live entries costs a re-verification of every family router on
     * the next lookup, so while it is inside the bound the entries are worth
     * keeping, and the bound is enforced by a clear rather than by tracking
     * which entry to evict.
     *
     * @param negative the negative cache
     * @param verified the positive cache
     * @param max the bound on the positive cache's entry count
     * @return the entries cleared from each cache, negative first
     * @since 0.9.72+
     */
    static int[] cleanupCaches(Map<?, ?> negative, Map<?, ?> verified, int max) {
        int nsz = negative.size();
        negative.clear();
        int vsz = 0;
        if (verified.size() > max) {
            vsz = verified.size();
            verified.clear();
        }
        return new int[] {nsz, vsz};
    }

    /**
     * <p>Periodic cleanup to prevent unbounded growth of the two caches.
     * Runs every hour via {@link SimpleTimer2}.
     */
    private void cleanup() {
        int[] cleared = cleanupCaches(_negativeCache, _verified, MAX_VERIFIED);
        if (cleared[0] > 0 && _log.shouldInfo())
            _log.info("Family negative cache cleared: " + cleared[0] + " entries");
        if (cleared[1] > 0 && _log.shouldInfo())
            _log.info("Family verified cache cleared: " + cleared[1] + " entries");
    }

    /**
     * <p>Caller must add family to RI also.
     * throws on all errors.
     *
     * @param family non-null, must match that we were initialized with or will throw GSE
     * @param h non-null
     * @return non-null options to be added to the RI
     * @throws GeneralSecurityException on null hash, null or changed family, or signing error
     */
    public Map<String, String> sign(String family, Hash h) throws GeneralSecurityException {
        if (_privkey == null) {
            _log.logAlways(Log.WARN, "family name now set, must restart router to generate or load keys");
            throw new GeneralSecurityException("family name now set, must restart router to generate or load keys");
        }
        if (h == null)
            throw new GeneralSecurityException("null router hash");
        if (!_fname.equals(family)) {
            _log.logAlways(Log.WARN, "family name changed, must restart router to generate or load new keys");
            throw new GeneralSecurityException("family name changed, must restart router to generate or load new keys");
        }
        byte[] nb = DataHelper.getUTF8(_fname);
        int len = nb.length + Hash.HASH_LENGTH;
        byte[] b = new byte[len];
        System.arraycopy(nb, 0, b, 0, nb.length);
        System.arraycopy(h.getData(), 0, b, nb.length, Hash.HASH_LENGTH);
        Signature sig = _context.dsa().sign(b, _privkey);
        if (sig == null)
            throw new GeneralSecurityException("sig failed");
        Map<String, String> rv = new HashMap<>(3);
        rv.put(OPT_NAME, family);
        rv.put(OPT_KEY, _pubkey.getType().getCode() + ":" + _pubkey.toBase64());
        rv.put(OPT_SIG, sig.toBase64());
        return rv;
    }

    /**
     * <p>Do we have a valid family?
     *
     * @return whether family is present
     * @since 0.9.28
     */
    public boolean hasFamily() {
        return _pubkey != null;
    }

    /**
     * <p>Get verified members of our family.
     * Will not contain ourselves.
     *
     * @return non-null, not a copy, do not modify
     * @since 0.9.28
     */
    public Set<Hash> getOurFamily() {
        return _ourFamily;
    }

    /**
     * <p>Get our family name.
     *
     * @return name or null
     * @since 0.9.28
     */
    public String getOurFamilyName() {
        return _fname;
    }

    /**
     * <p>Only STORED_KEY is fully trusted.
     * RI_KEY is Java with key in the RI.
     * NO_KEY is i2pd without a key in the RI.
     *
     * @since 0.9.54
     */
    public enum Result {
        /** <p>Router has no family option. */
        NO_FAMILY,
        /** <p>Router has a family name but no key and no stored certificate. */
        NO_KEY,
        /** <p>Router has a family name but no signature. */
        NO_SIG,
        /** <p>Family name changed since last verification. */
        NAME_CHANGED,
        /** <p>Signature changed since last verification, will re-verify. */
        SIG_CHANGED,
        /** <p>Signature could not be decoded. */
        INVALID_SIG,
        /** <p>Signature type is not available on this router. */
        UNSUPPORTED_SIG,
        /** <p>Key in the router info could not be decoded. */
        BAD_KEY,
        /** <p>Signature verification failed. */
        BAD_SIG,
        /** <p>Verified with a key in the router info. */
        RI_KEY,
        /** <p>Verified with a stored certificate. */
        STORED_KEY,
    }

    /**
     * <p>Cached name/sig/result.
     *
     * @since 0.9.54
     */
    private static class Verified {
        /** <p>The family name. */
        public final String name;
        /** <p>The family signature. */
        public final String sig;
        /** <p>The verification result. */
        public final Result result;
        /**
         * <p>Stores the family name, signature, and verification result.
         *
         * @param n family name
         * @param s signature string
         * @param r the outcome, {@link Result#RI_KEY} or
         *          {@link Result#STORED_KEY} for a success
         */
        public Verified(String n, String s, Result r) {
            name = n; sig = s; result = r;
        }
    }

    /**
     * <p>Verify the family signature in a RouterInfo.
     * This requires a family key in the RI,
     * or a certificate file for the family
     * in certificates/family.
     *
     * @param ri the RouterInfo whose family option names the family and whose signature is checked
     * @return the verification result
     */
    public Result verify(RouterInfo ri) {
        String name = ri.getOption(OPT_NAME);
        if (name == null)
            return Result.NO_FAMILY;
        Result rv = verify(ri, name);
        if (_log.shouldInfo())
            _log.info("Result: " + rv + " for " + name + " [" +
                      ri.getHash().toShortBase64() + "]");
        return rv;
    }

    /**
     * <p>Verify the family in a RouterInfo matches ours and the signature is good.
     * Returns false if we don't have a family and sig, or they don't.
     * Returns false for ourselves.
     *
     * @param ri the RouterInfo whose family option and signature are checked against our own family
     * @return true if family matches with good sig
     * @since 0.9.28
     */
    public boolean verifyOurFamily(RouterInfo ri) {
        if (_pubkey == null)
            return false;
        String name = ri.getOption(OPT_NAME);
        if (!_fname.equals(name))
            return false;
        Hash h = ri.getHash();
        if (_ourFamily.contains(h))
            return true;
        if (h.equals(_context.routerHash()))
            return false;
        boolean rv = verify(ri, name) == Result.STORED_KEY;
        if (rv) {
            _ourFamily.add(h);
            _log.logAlways(Log.INFO, "Found and verified member of our Family (" + _fname + "): [" + h.toShortBase64() + "]");
        } else {
            if (_log.shouldWarn())
                _log.warn("Found spoofed member of our Family (" + _fname + "): [" + h.toShortBase64() + "]");
        }
        return rv;
    }

    /**
     * <p>Verify the family in a RouterInfo, name already retrieved.
     *
     * @param ri the router whose family signature is checked
     * @param name the family name already read from the router, compared with the cached one
     * @return the verification result, NO_SIG when the router has no signature, otherwise the
     *         cached or freshly computed result
     * @since 0.9.28
     */
    private Result verify(RouterInfo ri, String name) {
        Hash h = ri.getHash();
        String ssig = ri.getOption(OPT_SIG);
        if (ssig == null) {
            if (_log.shouldInfo())
                _log.info("No signature detected for [" + h.toShortBase64() + "] (Family:" + name + ")");
            return Result.NO_SIG;
        }
        Verified v = _verified.get(h);
        if (v != null) {
            if (!v.name.equals(name))
                return Result.NAME_CHANGED;
            if (v.sig.equals(ssig))
                return v.result;
            // sig changed, fall thru to re-check
            _verified.remove(h);
        }
        SigningPublicKey spk;
        boolean isKnownKey;
        if (name.equals(_fname)) {
            // us
            spk = _pubkey;
            isKnownKey = true;
        } else {
            Result r = _negativeCache.get(h);
            if (r != null) {
                if ((_failCount.incrementAndGet() & 0x3f) != 0) {
                    if (_log.shouldInfo())
                        _log.info("Bad family (cached) [" + h.toShortBase64() + "] -> " + r);
                    return r;
                }
                // every once in a while, recheck in case of transient error
                _negativeCache.remove(h);
            }
            spk = _knownKeys.get(name);
            isKnownKey = spk != null;
            if (!isKnownKey) {
                // look for a b64 key in the RI
                String skey = ri.getOption(OPT_KEY);
                if (skey != null) {
                    int colon = skey.indexOf(':');
                    // switched from ';' to ':' during dev, remove this later
                    if (colon < 0)
                        colon = skey.indexOf(';');
                    if (colon > 0) {
                        try {
                            int code = Integer.parseInt(skey.substring(0, colon));
                            SigType type = SigType.getByCode(code);
                            if (type != null) {
                                byte[] bkey = Base64.decode(skey.substring(colon + 1));
                                if (bkey != null) {
                                    spk = new SigningPublicKey(type, bkey);
                                }
                            }
                        } catch (NumberFormatException e) {
                            if (_log.shouldInfo())
                                _log.info("Invalid base64 family key in RouterInfo [" + ri.getHash().toShortBase64() + ']', e);
                             _negativeCache.put(h, Result.BAD_KEY);
                             return Result.BAD_KEY;
                        } catch (IllegalArgumentException e) {
                            if (_log.shouldInfo())
                                _log.info("Invalid base64 family key in RouterInfo [" + ri.getHash().toShortBase64() + ']', e);
                             _negativeCache.put(h, Result.BAD_KEY);
                             return Result.BAD_KEY;
                        } catch (ArrayIndexOutOfBoundsException e) {
                            if (_log.shouldInfo())
                                _log.info("Invalid base64 family key in RouterInfo [" + ri.getHash().toShortBase64() + ']', e);
                             _negativeCache.put(h, Result.BAD_KEY);
                             return Result.BAD_KEY;
                        }
                    }
                }
                if (spk == null) {
                    _negativeCache.put(h, Result.NO_KEY);
                    if (_log.shouldInfo())
                        _log.info("No cert or valid key for [" + h.toShortBase64() + "] Family: " + name);
                    return Result.NO_KEY;
                }
            }
        }
        if (!spk.getType().isAvailable()) {
            _negativeCache.put(h, Result.UNSUPPORTED_SIG);
            if (_log.shouldInfo())
                _log.info("Unsupported crypto for signature for [" + h.toShortBase64() + "]");
            return Result.UNSUPPORTED_SIG;
        }
        byte[] bsig = Base64.decode(ssig);
        if (bsig == null) {
            _negativeCache.put(h, Result.INVALID_SIG);
            if (_log.shouldInfo())
                _log.info("Bad signature detected -> Unparseable signature" +
                      " * Router: [" + h.toShortBase64() + "] * Family: " + name);
            return Result.INVALID_SIG;
        }
        Signature sig;
        try {
            sig = new Signature(spk.getType(), bsig);
        } catch (IllegalArgumentException iae) {
            // wrong size (type mismatch)
            _negativeCache.put(h, Result.INVALID_SIG);
            if (_log.shouldInfo())
                _log.info("Bad signature detected for [" + h.toShortBase64() + "]", iae);
            return Result.INVALID_SIG;
        }
        byte[] nb = DataHelper.getUTF8(name);
        byte[] b = new byte[nb.length + Hash.HASH_LENGTH];
        System.arraycopy(nb, 0, b, 0, nb.length);
        System.arraycopy(ri.getHash().getData(), 0, b, nb.length, Hash.HASH_LENGTH);
        boolean ok = _context.dsa().verifySignature(sig, b, spk);
        Result rv;
        if (ok) {
            rv = isKnownKey ? Result.STORED_KEY : Result.RI_KEY;
            _verified.put(h, new Verified(name, ssig, rv));
        } else {
            rv = Result.BAD_SIG;
            _negativeCache.put(h, rv);
            if (_log.shouldInfo())
                _log.info(Log.packRow("Family signature rejected for " + name +
                                      " belonging to [" + h.toShortBase64() + ']',
                                      "Signature: " + ssig));
        }
        return rv;
    }

    /**
     * <p>Verify the family keystore can be opened and its aliases used.
     * Succeeds if it exists and we have a password, or it was created successfully.
     *
     * @param ks the keystore file to check, created when it does not exist
     * @throws GeneralSecurityException on keystore error
     */
    private void verifyKeyStore(File ks) throws GeneralSecurityException {
        if (ks.exists()) {
            if (_context.getProperty(PROP_KEY_PASSWORD) == null) {
                String s ="Family key error, must set " + PROP_KEY_PASSWORD + " in " +
                          (new File(_context.getConfigDir(), "router.config")).getAbsolutePath();
                _log.error(s);
                throw new GeneralSecurityException(s);
            }
            return;
        }
        File dir = ks.getParentFile();
        if (!dir.exists()) {
            File sdir = new SecureDirectory(dir.getAbsolutePath());
            if (!sdir.mkdirs()) {
                String s ="Family key error, must set " + PROP_KEY_PASSWORD + " in " +
                          (new File(_context.getConfigDir(), "router.config")).getAbsolutePath();
                _log.error(s);
                throw new GeneralSecurityException(s);
            }
        }

        try {
            createKeyStore(ks);
        } catch (IOException ioe) {
            throw new GeneralSecurityException("Failed to create NetDb Family keystore", ioe);
        }
    }

    /**
     * <p>Call out to keytool to create a new keystore with a keypair in it.
     * Trying to do this programatically is a nightmare, requiring either BouncyCastle
     * libs or using proprietary Sun libs, and it's a huge mess.
     * If successful, stores the keystore password and key password in {@code router.config}.
     *
     * @param ks the keystore file to create, together with its key pair
     * @throws GeneralSecurityException on all errors
     * @throws IOException if keytool cannot be run or the files cannot be written
     */
    private void createKeyStore(File ks) throws GeneralSecurityException, IOException {
        // make a random 48 character password (30 * 8 / 5)
        String keyPassword = KeyStoreUtil.randomString();
        // and one for the cname
        String cname = _fname + CN_SUFFIX;

        Object[] rv = KeyStoreUtil.createKeysAndCRL(ks, KeyStoreUtil.DEFAULT_KEYSTORE_PASSWORD, _fname, cname, "family",
                                                  DEFAULT_KEY_VALID_DAYS, DEFAULT_KEY_ALGORITHM,
                                                  DEFAULT_KEY_SIZE, keyPassword);

                Map<String, String> changes = new HashMap<>();
                changes.put(PROP_KEYSTORE_PASSWORD, KeyStoreUtil.DEFAULT_KEYSTORE_PASSWORD);
                changes.put(PROP_KEY_PASSWORD, keyPassword);
                changes.put(PROP_FAMILY_NAME, _fname);
                _context.router().saveConfig(changes, null);

            _log.logAlways(Log.INFO, "Created new private key for netdb family \"" + _fname +
                           "\" -> Keystore: " + ks.getAbsolutePath() +
                           "\n* Copy the keystore to the other routers in the family" +
                           "\n* Add these entries to their router.config file:" +
                           "\n* " + PROP_FAMILY_NAME + '=' + _fname +
                           "\n* " + PROP_KEYSTORE_PASSWORD + '=' + KeyStoreUtil.DEFAULT_KEYSTORE_PASSWORD +
                           "\n* " + PROP_KEY_PASSWORD + '=' + keyPassword);

        X509Certificate cert = (X509Certificate) rv[2];
        exportCert(cert);
        X509CRL crl = (X509CRL) rv[3];
        exportCRL(ks.getParentFile(), crl);
    }

    /**
     * <p>Save the public key certificate
     * so the clients can get to it.
     *
     * @param cert the family's certificate to write into the certificate directory
     */
    private void exportCert(X509Certificate cert) {
        File sdir = new SecureDirectory(_context.getConfigDir(), CERT_DIR);
        if (sdir.exists() || sdir.mkdirs()) {
            String name = _fname.replace("@", "_at_") + CERT_SUFFIX;
            File out = new File(sdir, name);
            boolean success = CertUtil.saveCert(cert, out);
            if (success) {
                _log.logAlways(Log.INFO, "Created new public key certificate for NetDb Family \"" + _fname +
                           "\" -> File: " + out.getAbsolutePath() +
                           "\n* The certificate is associated with your router identity" +
                           "\n* Copy it to the directory $I2P/" + CERT_DIR + " on each other router in the family" +
                           "\n* Give it to an I2P developer for inclusion in the next release");
            } else {
                _log.error("Saving the family key certificate failed");
            }
        } else {
            _log.error("Saving the family key certificate failed -> Directory not created");
        }
    }

    /**
     * <p>Save the CRL just in case.
     *
     * @param ksdir parent of directory to save in
     * @param crl the certificate revocation list to write out
     * @since 0.9.25
     */
    private void exportCRL(File ksdir, X509CRL crl) {
        File sdir = new SecureDirectory(ksdir, CRL_DIR);
        if (sdir.exists() || sdir.mkdirs()) {
            String name = KEYSTORE_PREFIX + _fname.replace("@", "_at_") + '-' + System.currentTimeMillis() + CRL_SUFFIX;
            File out = new File(sdir, name);
            boolean success = CertUtil.saveCRL(crl, out);
            if (success) {
                _log.logAlways(Log.INFO, "Created certificate revocation list (CRL) for NetDb Family \"" + _fname +
                           "\" -> File: " + out.getAbsolutePath() +
                           "\n* Back up the keystore and CRL files and keep them secure" +
                           "\n* If the private key is ever compromised, give the CRL to an I2P developer " +
                           "for publication");
            } else {
                _log.error("Saving the family key CRL failed");
            }
        } else {
            _log.error("Saving the family key CRL failed -> Directory not created");
        }
    }

    /**
     * <p>Load all the certs.
     *
     * @since 0.9.54
     */
    private void loadCerts() {
        File dir = new File(_context.getBaseDir(), CERT_DIR);
        File[] files = dir.listFiles(new FileSuffixFilter(CERT_SUFFIX));
        if (files == null) {
            _log.logAlways(Log.WARN, "No family keys loaded, contact packager");
            return;
        }
        for (File file : files) {
            String name = file.getName();
            name = name.substring(0, name.length() - CERT_SUFFIX.length());
            SigningPublicKey spk = loadCert(file);
            if (spk != null)
                _knownKeys.put(name, spk);
        }
        if (!_knownKeys.isEmpty()) {
            if (_log.shouldInfo())
                _log.info("Loaded " + _knownKeys.size() + " keys");
        } else {
            _log.logAlways(Log.WARN, "No family keys loaded, contact packager");
        }
    }

    /**
     * <p>Load a public key from a cert.
     *
     * @param file the certificate file to read
     * @return null on all errors
     */
    private SigningPublicKey loadCert(File file) {
        try {
            PublicKey pk = CertUtil.loadKey(file);
            return SigUtil.fromJavaKey(pk);
        } catch (GeneralSecurityException gse) {
            _log.error("Error loading Family key " + file, gse);
        } catch (IOException ioe) {
            _log.error("Error loading Family key " + file, ioe);
        }
        return null;
    }

    /**
     * <p>Load the private key for this family from the keystore.
     *
     * @param ks the keystore to read the family key from
     * @return non-null, throws on all errors
     * @throws GeneralSecurityException if no key password is set, the family key is missing, or
     *                                  the keystore cannot be read
     */
    private SigningPrivateKey getPrivKey(File ks) throws GeneralSecurityException {
        String ksPass = _context.getProperty(PROP_KEYSTORE_PASSWORD, KeyStoreUtil.DEFAULT_KEYSTORE_PASSWORD);
        String keyPass = _context.getProperty(PROP_KEY_PASSWORD);
        if (keyPass == null)
            throw new GeneralSecurityException("No key password, set " + PROP_KEY_PASSWORD +
                       " in " + (new File(_context.getConfigDir(), "router.config")).getAbsolutePath());
        try {
            PrivateKey pk = KeyStoreUtil.getPrivateKey(ks, ksPass, _fname, keyPass);
            if (pk == null)
                throw new GeneralSecurityException("Family key not found: " + _fname);
            // ensure the cert is there in case it needs to be exported
            String familyName = _fname.replace("@", "_at_");
            File dir = new File(_context.getBaseDir(), CERT_DIR);
            File file = new File(dir, familyName + CERT_SUFFIX);
            if (!file.exists())
                KeyStoreUtil.exportCert(ks, ksPass, _fname, file);
            return SigUtil.fromJavaKey(pk);
        } catch (IOException ioe) {
            throw new GeneralSecurityException("Error loading Family key " + _fname, ioe);
        }
    }

    /**
     * <p>CLI entry point for manual family key operations.
     * @param args the keystore file to create, followed by the family name to issue the keys under
     * @since 0.9.36
     */
    public static void main(String[] args) {
        if (args.length != 2) {
            System.err.println("Usage: FamilyKeyCrypto keystore.ks familyname"); // NOSONAR CLI tool
            System.exit(1);
        }
        File ks = new File(args[0]);
        if (ks.exists()) {
            System.err.println("Keystore already exists: " + ks); // NOSONAR CLI tool
            System.exit(1);
        }
        String fname = args[1];
        String cname = fname + CN_SUFFIX;
        String keyPassword = KeyStoreUtil.randomString();
        try {
            KeyStoreUtil.createKeysAndCRL(ks, KeyStoreUtil.DEFAULT_KEYSTORE_PASSWORD, fname, cname, "family",
                                          DEFAULT_KEY_VALID_DAYS, DEFAULT_KEY_ALGORITHM,
                                          DEFAULT_KEY_SIZE, keyPassword);
            String ksDir = I2PAppContext.KEYS_DIR_NAME + '/' + I2PAppContext.KEYSTORE_DIR_NAME;
            System.out.println("Family keys generated and saved in " + ks + '\n' +
                               "Copy to " + ksDir + '/' + KEYSTORE_PREFIX + fname + KEYSTORE_SUFFIX +
                               " in the i2p data directory\n" +
                               "Family key configuration for router.config:\n" +
                               PROP_FAMILY_NAME + '=' +  fname + '\n' +
                               PROP_KEYSTORE_PASSWORD + '=' + KeyStoreUtil.DEFAULT_KEYSTORE_PASSWORD + '\n' +
                               PROP_KEY_PASSWORD + '=' + keyPassword);
        } catch (Exception e) {
            System.err.println("Failed"); // NOSONAR CLI tool
            e.printStackTrace();
            System.exit(1);
        }
    }
}

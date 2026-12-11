package net.i2p.crypto;

/*
 * free (adj.): unencumbered; not under the control of others
 * No warranty of any kind, either expressed or implied.
 */

import net.i2p.util.SystemVersion;

import java.io.File;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.cert.CRLException;
import java.security.cert.X509Certificate;

/**
 * <p>Simple storage of each cert in a separate file in a directory.
 * Limited sanitization of filenames.
 *
 * @since 0.9.9, public since 0.9.28
 */
public class DirKeyRing implements KeyRing {

    /** <p>Directory the key files are read from and written to. */
    private final File _base;

    /**
     * <p>Constructor for a read-only keyring on the local filesystem.
     *
     * @param baseDir the directory holding one subdirectory per scope
     */
    public DirKeyRing(File baseDir) {
        _base = baseDir;
    }

    /**
     * <p>Load a public key from the certificate in the given scope.
     * Cert must be in the file (escaped keyName).crt,
     * and have a CN == keyName.
     * <p>
     * This DOES do a revocation check.
     * <p>
     * CN check unsupported on Android.
     *
     * @param keyName the key name, also the expected certificate CN
     * @param scope the directory under the keyring base
     * @param type the expected signature type, checked against the cert's
     * actual key type; null skips the check
     * @return null if file doesn't exist, throws on all other errors
     */
    @Override
    public PublicKey getKey(String keyName, String scope, SigType type) throws GeneralSecurityException, IOException {
        String fileName = keyName.replace("@", "_at_").replace("<", "_").replace(">", "_");
        File test = new File(fileName);
        if (test.getParent() != null) throw new IOException("Bad key name");
        File sd = new File(_base, scope);
        File kd = new File(sd, fileName + ".crt");
        if (!kd.exists()) return null;
        X509Certificate cert = CertUtil.loadCert(kd);
        if (CertUtil.isRevoked(cert)) throw new CRLException("Certificate is revoked");
        if (type != null) {
            // The declared signature type must match the cert's actual key
            // type. A DSA-declared SU3 verified against an RSA pin used to
            // fail only incidentally on the key class; fail here with a
            // clear error instead.
            SigAlgo expected = type.getBaseAlgorithm();
            SigAlgo actual = jcaAlgorithm(cert.getPublicKey().getAlgorithm());
            if (actual != null && actual != expected)
                throw new GeneralSecurityException("Cert key type " + cert.getPublicKey().getAlgorithm() +
                                                   " does not match expected " + expected + ": " + kd);
        }
        if (!SystemVersion.isAndroid()) {
            // getSubjectValue() unsupported on Android.
            // Any cert problems will be caught in non-Android testing.
            String cn = CertUtil.getSubjectValue(cert, "CN");
            if (!keyName.equals(cn)) throw new GeneralSecurityException("CN mismatch: " + cn);
        }
        return cert.getPublicKey();
    }

    /**
     * <p>Map a JCA public key algorithm name to a SigAlgo, or null if the
     * name is not recognized (check is then skipped).
     *
     * @param alg the JCA public key algorithm name
     * @return the matching signature algorithm, or null if unrecognized
     */
    private static SigAlgo jcaAlgorithm(String alg) {
        if ("DSA".equals(alg)) return SigAlgo.DSA;
        if ("EC".equals(alg) || "ECDSA".equals(alg)) return SigAlgo.EC;
        if ("RSA".equals(alg)) return SigAlgo.RSA;
        if ("EdDSA".equals(alg) || "Ed25519".equals(alg) || "Ed448".equals(alg)) return SigAlgo.EdDSA;
        return null;
    }

    /**
     * <p>Store a public key. Unimplemented, unused - this ring is read-only.
     *
     * @param keyName the key name
     * @param scope the directory under the keyring base
     * @param key the key that would be stored, ignored
     */
    @Override
    public void setKey(String keyName, String scope, PublicKey key) { /* nop */ }
}

package net.i2p.crypto;

import net.i2p.I2PAppContext;
import net.i2p.crypto.provider.I2PProvider;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.util.FileSuffixFilter;
import net.i2p.util.Log;
import net.i2p.util.SecureFileOutputStream;
import net.i2p.util.SystemVersion;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.CRL;
import java.security.cert.CRLException;
import java.security.cert.CertStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateFactory;
import java.security.cert.CollectionCertStoreParameters;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.security.spec.KeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import javax.security.auth.x500.X500Principal;

import java.nio.charset.StandardCharsets;
/**
 * <p>Java X.509 certificate utilities, consolidated from various places.
 *
 * @since 0.9.9
 */
public final class CertUtil {

    /** <p>Utility class. */
    private CertUtil() {}

    /** <p>Directory the certificates are kept in. */
    private static final String CERT_DIR = "certificates";
    /** <p>Directory the revocations are kept in. */
    private static final String REVOCATION_DIR = "revocations";
    /** <p>Line length used when writing a certificate. */
    private static final int LINE_LENGTH = 64;

    static {
        I2PProvider.addProvider();
    }

    /**
     * <p>Write a certificate to a file in base64 format.
     *
     * @param cert the certificate to save
     * @param file the file to write to
     * @return true if the file was written, false on an encoding or IO error
     * @since 0.8.2, moved from SSLEepGet in 0.9.9
     */
    public static boolean saveCert(Certificate cert, File file) {
        try (OutputStream os = new FileOutputStream(file)) {
            exportCert(cert, os);
            return true;
        } catch (CertificateEncodingException cee) {
            error("Error writing X509 Certificate " + file.getAbsolutePath(), cee);
            return false;
        } catch (IOException ioe) {
            error("Error writing X509 Certificate " + file.getAbsolutePath(), ioe);
            return false;
        }
    }

    /**
     * <p>Writes the private key and all certs in base64 format.
     * Does NOT close the stream. Throws on all errors.
     *
     * @param pk non-null
     * @param certs certificate chain, null or empty to export pk only
     * @param out the output stream to write to
     * @throws InvalidKeyException if the key does not support encoding
     * @throws CertificateEncodingException if a cert does not support encoding
     * @throws IOException if the write fails
     * @throws GeneralSecurityException on any other security error
     * @since 0.9.24
     */
    public static void exportPrivateKey(PrivateKey pk, Certificate[] certs, OutputStream out) throws IOException, GeneralSecurityException {
        exportPrivateKey(pk, out);
        if (certs == null) {
            return;
        }
        for (int i = 0; i < certs.length; i++) {
            exportCert(certs[i], out);
        }
    }

    /**
     * <p>Modified from:
     * http://www.exampledepot.com/egs/java.security.cert/ExportCert.html
     * <p>
     * Writes a certificate in base64 format.
     * Does NOT close the stream. Throws on all errors.
     *
     * @param cert the certificate to export
     * @param out the output stream to write to
     * @throws IOException if the write fails
     * @throws CertificateEncodingException if the certificate cannot be encoded
     * @since 0.9.24, pulled out of {@link #saveCert}, public since 0.9.25
     */
    public static void exportCert(Certificate cert, OutputStream out) throws IOException, CertificateEncodingException {
        // Get the encoded form which is suitable for exporting
        byte[] buf = cert.getEncoded();
        writePEM(buf, "CERTIFICATE", out);
    }

    /**
     * <p>Modified from:
     * http://www.exampledepot.com/egs/java.security.cert/ExportCert.html
     * <p>
     * Writes a private key in base64 format.
     * Does NOT close the stream. Throws on all errors.
     *
     * @param pk the private key to export
     * @param out where to write the PEM block, not closed
     * @throws IOException if the write to out fails
     * @throws InvalidKeyException if the key does not support encoding
     * @since 0.9.24
     */
    private static void exportPrivateKey(PrivateKey pk, OutputStream out) throws IOException, InvalidKeyException {
        // Get the encoded form which is suitable for exporting
        byte[] buf = pk.getEncoded();
        if (buf == null) {
            throw new InvalidKeyException("encoding unsupported for this key");
        }
        writePEM(buf, "PRIVATE KEY", out);
    }

    /**
     * <p>Modified from:
     * http://www.exampledepot.com/egs/java.security.cert/ExportCert.html
     * <p>
     * Writes data in base64 format.
     * Does NOT close the stream. Throws on all errors.
     *
     * @param buf the data to base64-encode into the PEM body
     * @param what the PEM label, e.g. "PRIVATE KEY", used in the BEGIN and END lines
     * @param out where to write the PEM block, not closed
     * @throws IOException if the write to out fails
     * @since 0.9.25 consolidated from other methods
     */
    private static void writePEM(byte[] buf, String what, OutputStream out) throws IOException {
        PrintWriter wr = new PrintWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
        wr.println("-----BEGIN " + what + "-----");
        String b64 = Base64.encode(buf, true); // true = use standard alphabet
        for (int i = 0; i < b64.length(); i += LINE_LENGTH) {
            wr.println(b64.substring(i, Math.min(i + LINE_LENGTH, b64.length())));
        }
        wr.println("-----END " + what + "-----");
        wr.flush();
        if (wr.checkError()) {
            throw new IOException("Failed write to " + out);
        }
    }

    /**
     * <p>Get the set of Subject Alternative Names, including
     * DNSNames, RFC822Names, IPv4 and v6 addresses as strings.
     * <p>
     * see {@link java.security.cert.X509Certificate#getSubjectAlternativeNames}.
     *
     * @param cert the certificate to extract names from
     * @return non-null, empty on error or none found
     * @since 0.9.34
     */
    public static Set<String> getSubjectAlternativeNames(X509Certificate cert) {
        Set<String> rv = new HashSet<>(8);
        try {
            Collection<List<?>> c = cert.getSubjectAlternativeNames();
            if (c != null) {
                for (List<?> list : c) {
                    try {
                        rv.add((String) list.get(1));
                    } catch (ClassCastException cce) { /* ignored */ }
                }
            }
        } catch (GeneralSecurityException gse) { /* ignored */ }
        return rv;
    }

    /**
     * <p>Get a value out of the subject distinguished name.
     * <p>
     * Warning - unsupported in Android (no javax.naming), returns null.
     *
     * @param cert certificate whose subject X500Principal is searched
     * @param type the DN attribute to read, e.g. "CN"
     * @return the subject value
     */
    public static String getSubjectValue(X509Certificate cert, String type) {
        X500Principal p = cert.getSubjectX500Principal();
        return getValue(p, type);
    }

    /**
     * <p>Get a value out of the issuer distinguished name.
     * <p>
     * Warning - unsupported in Android (no javax.naming), returns null.
     *
     * @param cert certificate whose issuer X500Principal is searched
     * @param type the DN attribute to read, e.g. "CN"
     * @return the issuer value
     * @since 0.9.24
     */
    public static String getIssuerValue(X509Certificate cert, String type) {
        X500Principal p = cert.getIssuerX500Principal();
        return getValue(p, type);
    }

    /**
     * <p>Get a value out of a X500Principal.
     * <p>
     * Warning - unsupported in Android (no javax.naming), returns null.
     *
     * @param p the X500Principal
     * @param type the DN attribute to read, e.g. "CN"
     * @return the attribute value, or null if absent, p is null, or on Android
     */
    private static String getValue(X500Principal p, String type) {
        if (SystemVersion.isAndroid()) {
            error("Reading a value from a X500Principal is not supported on Android " +
                  "(no javax.naming)", new UnsupportedOperationException());
            return null;
        }
        if (p == null) {
            return null;
        }
        type = type.toUpperCase(Locale.US);
        String subj = p.getName();
        // Use reflection for this to avoid VerifyErrors on some Androids
        try {
            Class<?> ldapName = Class.forName("javax.naming.ldap.LdapName");
            Constructor<?> ldapCtor = ldapName.getConstructor(String.class);
            Object name = ldapCtor.newInstance(subj);
            Method getRdns = ldapName.getDeclaredMethod("getRdns");
            Class<?> rdnClass = Class.forName("javax.naming.ldap.Rdn");
            Method getType = rdnClass.getDeclaredMethod("getType");
            Method getValue = rdnClass.getDeclaredMethod("getValue");
            for (Object rdn : (List) getRdns.invoke(name)) {
                if (type.equals(((String) getType.invoke(rdn)).toUpperCase(Locale.US))) {
                    return (String) getValue.invoke(rdn);
                }
            }
        } catch (ClassNotFoundException e) { /* ignored */ } catch (IllegalAccessException e) { /* ignored */ } catch (InstantiationException e) { /* ignored */ } catch (InvocationTargetException e) { /* ignored */ } catch (NoSuchMethodException e) { /* ignored */ }
        return null;
    }

    /**
     * <p>Records a certificate error for display.
     *
     * @param msg what went wrong
     * @param t the exception, may be null
     */
    private static void error(String msg, Throwable t) {
        log(I2PAppContext.getGlobalContext(), Log.ERROR, msg, t);
    }

    /**
     * <p>Logs a certificate message at a given level.
     *
     * @param ctx the context to log through
     * @param level the log level
     * @param msg a description of what happened
     * @param t the exception, may be null
     */
    private static void log(I2PAppContext ctx, int level, String msg, Throwable t) {
        Log l = ctx.logManager().getLog(CertUtil.class);
        l.log(level, msg, t);
    }

    /**
     * <p>Get the Java public key from a X.509 certificate file.
     * Throws if the certificate is invalid (e.g. expired).
     * <p>
     * This DOES check for revocation.
     *
     * @param kd the certificate file
     * @return non-null, throws on all errors including certificate invalid
     * @throws IOException if the file cannot be read
     * @throws GeneralSecurityException if the certificate is invalid
     * @since 0.9.24 moved from {@link SU3File} private method
     */
    public static PublicKey loadKey(File kd) throws IOException, GeneralSecurityException {
        X509Certificate cert = loadCert(kd);
        if (isRevoked(cert)) {
            throw new CRLException("Certificate is revoked");
        }
        return cert.getPublicKey();
    }

    /**
     * <p>Get the certificate from a X.509 certificate file.
     * Throws if the certificate is invalid (e.g. expired).
     * <p>
     * This does NOT check for revocation.
     * This verifies the signature assuming the cert is self-signed.
     * A non-self-issued (chain) cert that fails self-verification only
     * logs a warning, as of 0.9.54; a self-issued cert with a bad
     * signature throws.
     * We do NOT fetch additional certs or attempt to validate a cert up the chain.
     *
     * @param kd the certificate file
     * @return non-null, throws on all errors including certificate invalid
     * @throws IOException if the file cannot be read
     * @throws GeneralSecurityException if the certificate is invalid
     * @since 0.9.24 adapted from SU3File private method
     */
    public static X509Certificate loadCert(File kd) throws IOException, GeneralSecurityException {
        try (InputStream fis = new FileInputStream(kd)) {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            X509Certificate cert = (X509Certificate) cf.generateCertificate(fis);
            cert.checkValidity();
            try {
                cert.verify(cert.getPublicKey());
            } catch (Exception e) {
                // A self-issued cert that does not verify against its own key
                // is definitively broken - fail. A cert whose issuer differs
                // from its subject is a chain cert and is not expected to
                // self-verify, so it keeps the warn-only behavior of 0.9.54.
                if (cert.getIssuerX500Principal().equals(cert.getSubjectX500Principal()))
                    throw new GeneralSecurityException("Cert is self-issued but has a bad signature: " + kd, e);
                System.out.println("Warning: Cert is not self-signed or has a bad signature: " + kd + " - " + e);
            }
            return cert;
        } catch (IllegalArgumentException iae) {
            // java 1.8.0_40-b10, openSUSE
            // Exception in thread "main" java.lang.IllegalArgumentException: Input byte array has wrong 4-byte ending unit
            // at java.util.Base64$Decoder.decode0(Base64.java:704)
            throw new GeneralSecurityException("cert error", iae);
        }
    }

    /**
     * <p>Get a single Private Key from an input stream.
     * Does NOT close the stream.
     *
     * @param in the input stream to read from
     * @return non-null, non-empty, throws on all errors including certificate invalid
     * @throws IOException if the read fails
     * @throws GeneralSecurityException if the key is invalid
     * @since 0.9.25
     */
    public static PrivateKey loadPrivateKey(InputStream in) throws IOException, GeneralSecurityException {
        try {
            String line;
            while ((line = DataHelper.readLine(in)) != null) {
                if (line.startsWith("---") && line.contains("BEGIN") && line.contains("PRIVATE")) {
                    break;
                }
            }
            if (line == null) {
                throw new IOException("no private key found");
            }
            StringBuilder buf = new StringBuilder(128);
            while ((line = DataHelper.readLine(in)) != null) {
                if (line.startsWith("---")) {
                    break;
                }
                buf.append(line.trim());
            }
            if (buf.length() <= 0) {
                throw new IOException("no private key found");
            }
            byte[] data = Base64.decode(buf.toString(), true);
            if (data == null) {
                throw new CertificateEncodingException("bad base64 cert");
            }
            PrivateKey rv = null;
            // try all the types
            KeySpec ks = new PKCS8EncodedKeySpec(data);
            for (SigAlgo algo : EnumSet.allOf(SigAlgo.class)) {
                try {
                    String alg = algo.getName();
                    KeyFactory kf = KeyFactory.getInstance(alg);
                    rv = kf.generatePrivate(ks);
                    break;
                } catch (GeneralSecurityException gse) {
                    /* this SigAlgo does not match the key; try the next one */
                }
            }
            if (rv == null) {
                throw new InvalidKeyException("unsupported key type");
            }
            return rv;
        } catch (IllegalArgumentException iae) {
            // java 1.8.0_40-b10, openSUSE
            // Exception in thread "main" java.lang.IllegalArgumentException: Input byte array has wrong 4-byte ending unit
            // at java.util.Base64$Decoder.decode0(Base64.java:704)
            throw new GeneralSecurityException("key error", iae);
        }
    }

    /**
     * <p>Get one or more certificates from an input stream.
     * Throws if any certificate is invalid (e.g. expired).
     * Does NOT close the stream.
     * <p>
     * This does NOT check for revocation.
     *
     * @param in the input stream to read from
     * @return non-null, non-empty, throws on all errors including certificate invalid
     * @throws IOException if the read fails
     * @throws GeneralSecurityException if any certificate is invalid
     * @since 0.9.25
     */
    public static List<X509Certificate> loadCerts(InputStream in) throws IOException, GeneralSecurityException {
        try (InputStream s = in) {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Collection<? extends Certificate> certs = cf.generateCertificates(s);
            List<X509Certificate> rv = new ArrayList<>(certs.size());
            for (Certificate cert : certs) {
                if (!(cert instanceof X509Certificate)) {
                    throw new GeneralSecurityException("Not a X.509 cert");
                }
                X509Certificate xcert = (X509Certificate) cert;
                xcert.checkValidity();
                rv.add(xcert);
            }
            if (rv.isEmpty()) {
                throw new IOException("No certs found");
            }
            return rv;
        } catch (IllegalArgumentException iae) {
            // java 1.8.0_40-b10, openSUSE
            // Exception in thread "main" java.lang.IllegalArgumentException: Input byte array has wrong 4-byte ending unit
            // at java.util.Base64$Decoder.decode0(Base64.java:704)
            throw new GeneralSecurityException("Certificate error", iae);
        }
    }

    /**
     * <p>Write a CRL to a file in base64 format.
     *
     * @param crl the CRL to save
     * @param file the file to write to
     * @return true if the file was written, false on a CRL or IO error
     * @since 0.9.25
     */
    public static boolean saveCRL(X509CRL crl, File file) {
        OutputStream os = null;
        try {
            os = new SecureFileOutputStream(file);
            exportCRL(crl, os);
            return true;
        } catch (CRLException ce) {
            error("Error writing X509 CRL " + file.getAbsolutePath(), ce);
            return false;
        } catch (IOException ioe) {
            error("Error writing X509 CRL " + file.getAbsolutePath(), ioe);
            return false;
        } finally {
            try {
                if (os != null) os.close();
            } catch (IOException foo) { /* ignored */ }
        }
    }

    /**
     * <p>Writes a CRL in base64 format.
     * Does NOT close the stream. Throws on all errors.
     *
     * @param crl the CRL to export
     * @param out the output stream to write to
     * @throws IOException if the write fails
     * @throws CRLException if the crl does not support encoding
     * @since 0.9.25
     */
    public static void exportCRL(X509CRL crl, OutputStream out) throws IOException, CRLException {
        byte[] buf = crl.getEncoded();
        writePEM(buf, "X509 CRL", out);
    }

    /**
     * <p>Is the certificate revoked?
     * This loads the CRLs from disk.
     * For efficiency, call {@link #loadCRLs()} and then pass to isRevoked().
     *
     * @param cert the certificate to check
     * @return true if revoked
     * @since 0.9.25
     */
    public static boolean isRevoked(Certificate cert) {
        return isRevoked(I2PAppContext.getGlobalContext(), cert);
    }

    /**
     * <p>Is the certificate revoked?
     * This loads the CRLs from disk.
     * For efficiency, call loadCRLs() and then pass to {@link #isRevoked}.
     *
     * @param ctx context used to locate and parse the CRLs
     * @param cert the certificate to check
     * @return true if revoked
     * @since 0.9.25
     */
    public static boolean isRevoked(I2PAppContext ctx, Certificate cert) {
        CertStore store = loadCRLs(ctx);
        return isRevoked(store, cert);
    }

    /**
     * <p>Is the certificate revoked?
     *
     * @param store the cert store containing CRLs
     * @param cert the certificate to check
     * @return true if revoked
     * @since 0.9.25
     */
    public static boolean isRevoked(CertStore store, Certificate cert) {
        try {
            for (CRL crl : store.getCRLs(null)) {
                if (crl.isRevoked(cert)) {
                    return true;
                }
            }
        } catch (GeneralSecurityException gse) { /* ignored */ }
        return false;
    }

    /**
     * <p>Load CRLs from standard locations.
     *
     * @return non-null, possibly empty
     * @since 0.9.25
     */
    public static CertStore loadCRLs() {
        return loadCRLs(I2PAppContext.getGlobalContext());
    }

    /**
     * <p>Load CRLs from standard locations.
     *
     * @param ctx the application context
     * @return non-null, possibly empty
     * @since 0.9.25
     */
    public static CertStore loadCRLs(I2PAppContext ctx) {
        Set<X509CRL> crls = new HashSet<>(8);
        File dir = new File(ctx.getBaseDir(), CERT_DIR);
        dir = new File(dir, REVOCATION_DIR);
        loadCRLs(crls, dir);
        boolean diff = true;
        try {
            diff = !ctx.getBaseDir().getCanonicalPath().equals(ctx.getConfigDir().getCanonicalPath());
        } catch (IOException ioe) { /* ignored */ }
        if (diff) {
            File dir2 = new File(ctx.getConfigDir(), CERT_DIR);
            dir2 = new File(dir2, REVOCATION_DIR);
            loadCRLs(crls, dir2);
        }
        CollectionCertStoreParameters ccsp = new CollectionCertStoreParameters(crls);
        try {
            return CertStore.getInstance("Collection", ccsp);
        } catch (GeneralSecurityException gse) {
            error("Building the CRL CertStore failed", gse); // shouldn't happen
            throw new UnsupportedOperationException(gse);
        }
    }

    /**
     * <p>Load CRLs from the directory into the set.
     *
     * @param crls the set to add CRLs to
     * @param dir the directory to load from
     * @since 0.9.25
     */
    private static void loadCRLs(Set<X509CRL> crls, File dir) {
        if (dir.exists() && dir.isDirectory()) {
            File[] files = dir.listFiles(new FileSuffixFilter(".crl"));
            if (files != null) {
                for (int i = 0; i < files.length; i++) {
                    File f = files[i];
                    try {
                        X509CRL crl = loadCRL(f);
                        crls.add(crl);
                    } catch (IOException ioe) {
                        error("Cannot load CRL from " + f, ioe);
                    } catch (GeneralSecurityException crle) {
                        error("Cannot load CRL from " + f, crle);
                    }
                }
            }
        }
    }

    /**
     * <p>Load a CRL.
     *
     * @param file the CRL file to read
     * @return non-null, possibly empty
     * @throws IOException if the file cannot be opened or read
     * @throws GeneralSecurityException if the CRL cannot be parsed
     * @since 0.9.25
     */
    private static X509CRL loadCRL(File file) throws IOException, GeneralSecurityException {
        try (InputStream in = new FileInputStream(file)) {
            return loadCRL(in);
        }
    }

    /**
     * <p>Load a CRL. Does NOT Close the stream.
     *
     * @param in the input stream to read from
     * @return non-null
     * @throws GeneralSecurityException if the CRL cannot be loaded
     * @since 0.9.25 public since 0.9.26
     */
    public static X509CRL loadCRL(InputStream in) throws GeneralSecurityException {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        return (X509CRL) cf.generateCRL(in);
    }

    /**
     * <p>For testing purposes.
     * @param args a command verb followed by a file path; args[0] selects
     *             the operation and args[1] is the file it is applied to
     */
    public static final void main(String[] args) {
        if (args.length < 2) {
            System.out.println("Usage: [loadcert | loadcrl | loadcrldir | loadcrldirs | isrevoked | loadprivatekey | checkall] file");
            System.exit(1);
        }
        try {
            File f = new File(args[1]);
            if (args[0].equals("loadcert")) {
                X509Certificate cert = loadCert(f);
                PublicKey pub = cert.getPublicKey();
                SigningPublicKey spk = SigUtil.fromJavaKey(pub);
                System.out.println("Loaded " + spk + ' ' + spk.toBase64());
            } else if (args[0].equals("loadcrl")) {
                loadCRL(f);
            } else if (args[0].equals("loadcrldir")) {
                Set<X509CRL> crls = new HashSet<>(8);
                loadCRLs(crls, f);
                System.out.println("Found " + crls.size() + " CRLs");
            } else if (args[0].equals("loadcrldirs")) {
                CertStore store = loadCRLs(I2PAppContext.getGlobalContext());
                Collection<? extends CRL> crls = store.getCRLs(null);
                System.out.println("Found " + crls.size() + " CRLs");
            } else if (args[0].equals("isrevoked")) {
                Certificate cert = loadCert(f);
                boolean rv = isRevoked(I2PAppContext.getGlobalContext(), cert);
                System.out.println("Revoked? " + rv);
            } else if (args[0].equals("loadprivatekey")) {
                PrivateKey priv = loadPrivateKey(new FileInputStream(f));
                SigningPrivateKey spk = SigUtil.fromJavaKey(priv);
                System.out.println("Found private key: " + spk);
            } else if (args[0].equals("checkall")) {
                checkAll(f);
            } else {
                System.out.println("Usage: [loadcert | loadcrl | loadcrldir | loadcrldirs | isrevoked | loadprivatekey | checkall] file");
            }

        } catch (Exception e) {
            e.printStackTrace();
            System.exit(1);
        }
    }

    /**
     * <p>CertUtil.main() warns about a certificate that expires within this
     * much time from now - six months.
     */
    private static final long CHECK = 180 * 24 * 60 * 60 * 1000L;

    /**
     * <p>For use in the build process.
     *
     * @param dir the data directory holding the certificates and the
     *            revocation subdirectory
     * @return 0 for success, nonzero for failure
     * @since 0.9.38
     */
    private static int checkAll(File dir) {
        int good = 0;
        int soon = 0;
        int bad = 0;
        Set<X509CRL> crls = new HashSet<>(8);
        File rdir = new File(dir, REVOCATION_DIR);
        loadCRLs(crls, rdir);
        CollectionCertStoreParameters ccsp = new CollectionCertStoreParameters(crls);
        CertStore store;
        try {
            store = CertStore.getInstance("Collection", ccsp);
        } catch (GeneralSecurityException gse) {
            error("Building the CRL CertStore failed", gse); // shouldn't happen
            throw new UnsupportedOperationException(gse);
        }
        long now = System.currentTimeMillis();
        File[] dirs = dir.listFiles();
        if (dirs != null) {
            for (int i = 0; i < dirs.length; i++) {
                File d = dirs[i];
                if (!d.isDirectory()) {
                    continue;
                }
                if (d.getName().equals(REVOCATION_DIR)) {
                    continue;
                }
                File[] files = d.listFiles(new FileSuffixFilter(".crt"));
                if (files != null) {
                    for (int j = 0; j < files.length; j++) {
                        File f = files[j];
                        try {
                            X509Certificate cert = loadCert(f);
                            if (isRevoked(store, cert)) {
                                System.out.println("ERROR: Revoked cert " + f);
                                bad++;
                                continue;
                            }
                            long exp = cert.getNotAfter().getTime() - now;
                            if (exp < CHECK) {
                                System.out.println("**** WARNING: Cert " + f + " expires in " + DataHelper.formatDuration(exp));
                                soon++;
                            } else {
                                good++;
                            }
                        } catch (IOException ioe) {
                            System.out.println("**** ERROR: Cannot load cert from " + f + ": " + ioe);
                            bad++;
                        } catch (java.security.cert.CertificateExpiredException cee) {
                            System.out.println("**** WARNING: Cert expired " + f + ": " + cee);
                            bad++;
                        } catch (GeneralSecurityException gse) {
                            System.out.println("**** ERROR: Cannot load cert from " + f + ": " + gse);
                            bad++;
                        }
                    }
                }
            }
        }
        System.out.println("Found " + good + " valid certs, " + bad + " bad certs, " + soon + " soon to expire certs");
        return (bad > 0) ? 1 : 0;
    }
}

package net.i2p.crypto;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.ProviderException;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.i2p.I2PAppContext;
import net.i2p.crypto.provider.I2PProvider;
import net.i2p.data.Base32;
import net.i2p.data.DataHelper;
import net.i2p.util.FileUtil;
import net.i2p.util.Log;
import net.i2p.util.SecureDirectory;
import net.i2p.util.SecureFileOutputStream;
import net.i2p.util.ShellCommand;
import net.i2p.util.SystemVersion;

/**
 * <p>Keystore utilities, consolidated from various places.
 *
 * @since 0.9.9
 */
@SuppressWarnings("PMD.CloseResource")
public final class KeyStoreUtil {

    /**
     * <p>Constructor. Every helper works on the KeyStore it is given, so an instance
     * carries no state.
     */
    public KeyStoreUtil() {}

    /** <p>Whether the blacklist warning has been logged. */
    private static boolean _blacklistLogged;

    /**
     * <p>Well-known JKS password used when no other is configured.
     */
    public static final String DEFAULT_KEYSTORE_PASSWORD = "changeit";
    /** <p>Default algorithm for the router keys. */
    private static final String DEFAULT_KEY_ALGORITHM = "RSA";
    /** <p>Default router key size, in bits. */
    private static final int DEFAULT_KEY_SIZE = 2048;
    /** <p>Default algorithm for the CA keys. */
    private static final String DEFAULT_CA_KEY_ALGORITHM = "EC";
    /** <p>Default CA key size, in bits. */
    private static final int DEFAULT_CA_KEY_SIZE = 256;
    /** <p>Default time a generated certificate stays valid. */
    private static final int DEFAULT_KEY_VALID_DAYS = 3652; // 10 years

    static {
        I2PProvider.addProvider();
    }

    /**
     * <p>SHA1 hashes
     * <p>
     * No reports of some of these in a Java keystore but just to be safe...
     * CNNIC ones are in Ubuntu keystore.
     * <p>
     * In comments below are the serial numer, CN, and OU.
     */
    private static final String[] BLACKLIST_SHA1 = new String[] {
        // CNNIC https://googleonlinesecurity.blogspot.com/2015/03/maintaining-digital-certificate-security.html
        // new BigInteger("49:33:00:01".replace(":", ""), 16),
        // "CNNIC ROOT",
        // null,
        "8b:af:4c:9b:1d:f0:2a:92:f7:da:12:8e:b9:1b:ac:f4:98:60:4b:6f",

        // CNNIC EV root https://bugzilla.mozilla.org/show_bug.cgi?id=607208
        // new BigInteger("48:9f:00:01".replace(":", ""), 16),
        // "China Internet Network Information Center EV Certificates Root",
        // null,
        "4f:99:aa:93:fb:2b:d1:37:26:a1:99:4a:ce:7f:f0:05:f2:93:5d:1e",

        // Superfish http://blog.erratasec.com/2015/02/extracting-superfish-certificate.html
        // new BigInteger("d2:fc:13:87:a9:44:dc:e7".replace(":", ""), 16),
        // "Superfish, Inc.",
        // null,
        "c8:64:48:48:69:d4:1d:2b:0d:32:31:9c:5a:62:f9:31:5a:af:2c:bd",

        // eDellRoot https://www.reddit.com/r/technology/comments/3twmfv/dell_ships_laptops_with_rogue_root_ca_exactly/
        // new BigInteger("6b:c5:7b:95:18:93:aa:97:4b:62:4a:c0:88:fc:3b:b6".replace(":", ""), 16),
        // "eDellRoot",
        // null,
        "98:a0:4e:41:63:35:77:90:c4:a7:9e:6d:71:3f:f0:af:51:fe:69:27",

        // DSDTestProvider
        // https://blog.hboeck.de/archives/876-Superfish-2.0-Dangerous-Certificate-on-Dell-Laptops-breaks-encrypted-HTTPS-Connections.html
        // serial number is actually negative; hex string as reported by certtool below
        // new BigInteger("a4:4c:38:47:f8:ee:71:80:43:4d:b1:80:b9:a7:e9:62".replace(":", ""), 16)
        // new BigInteger("-5b:b3:c7:b8:07:11:8e:7f:bc:b2:4e:7f:46:58:16:9e".replace(":", ""), 16),
        // "DSDTestProvider",
        // null,
        "02:c2:d9:31:06:2d:7b:1d:c2:a5:c7:f5:f0:68:50:64:08:1f:b2:21",

        // Verisign G1 Roots
        // https://googleonlinesecurity.blogspot.com/2015/12/proactive-measures-in-digital.html
        // https://knowledge.symantec.com/support/ssl-certificates-support/index?page=content&id=ALERT1941
        // SHA-1
        // new BigInteger("3c:91:31:cb:1f:f6:d0:1b:0e:9a:b8:d0:44:bf:12:be".replace(":", ""), 16),
        // null,
        // "Class 3 Public Primary Certification Authority",
        "a1:db:63:93:91:6f:17:e4:18:55:09:40:04:15:c7:02:40:b0:ae:6b",

        // MD2
        // new BigInteger("70:ba:e4:1d:10:d9:29:34:b6:38:ca:7b:03:cc:ba:bf".replace(":", ""), 16),
        // null,
        // "Class 3 Public Primary Certification Authority",
        "74:2c:31:92:e6:07:e4:24:eb:45:49:54:2b:e1:bb:c5:3e:61:74:e2",

        // Comodo SHA1 https://cabforum.org/pipermail/public/2015-December/006500.html
        // https://bugzilla.mozilla.org/show_bug.cgi?id=1208461
        // new BigInteger("44:be:0c:8b:50:00:21:b4:11:d3:2a:68:06:a9:ad:69".replace(":", ""), 16)
        // "UTN - DATACorp SGC"
        // null
        "58:11:9f:0e:12:82:87:ea:50:fd:d9:87:45:6f:4f:78:dc:fa:d6:d4"
    };

    /** <p>Fingerprint hashes of revoked certificates. */
    private static final Set<SHA1Hash> _blacklist = new HashSet<>(16);

    static {
        for (int i = 0; i < BLACKLIST_SHA1.length; i++) {
            String s = BLACKLIST_SHA1[i].replace(":", "");
            BigInteger bi = new BigInteger(s, 16);
            byte[] b = bi.toByteArray();
            if (b.length == 21) {
                byte[] b2 = new byte[20];
                System.arraycopy(b, 1, b2, 0, 20);
                b = b2;
            }
            SHA1Hash h = new SHA1Hash(b);
            _blacklist.add(h);
        }
    }

    /**
     * <p>Create a new KeyStore object, and load it from ksFile if it is
     * non-null and it exists.
     * If ksFile is non-null and it does not exist, create a new empty
     * keystore file.
     *
     * @param ksFile may be null
     * @param password may be null
     * @return the keystore, loaded from ksFile if it existed and otherwise newly initialized
     * @throws GeneralSecurityException if keystore operations fail
     * @throws IOException if file operations fail
     */
    public static KeyStore createKeyStore(File ksFile, String password) throws GeneralSecurityException, IOException {
        boolean exists = ksFile != null && ksFile.exists();
        char[] pwchars = password != null ? password.toCharArray() : null;
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        if (exists) {
            try (InputStream fis = new FileInputStream(ksFile)) {
                ks.load(fis, pwchars);
            }
        }
        if (ksFile != null && !exists) {
            try (OutputStream fos = new SecureFileOutputStream(ksFile)) {
                // must be initted
                ks.load(null, DEFAULT_KEYSTORE_PASSWORD.toCharArray());
                ks.store(fos, pwchars);
            }
        }
        return ks;
    }

    /**
     * <p>Loads certs from location of javax.net.ssl.keyStore property,
     * else from $JAVA_HOME/lib/security/jssecacerts,
     * else from $JAVA_HOME/lib/security/cacerts.
     *
     * @return null on catastrophic failure, returns empty KeyStore if can't load system file
     * @since 0.8.2, moved from {@link net.i2p.util.SSLEepGet#initSSLContext} in 0.9.9
     */
    public static KeyStore loadSystemKeyStore() {
        KeyStore ks;
        try {
            ks = KeyStore.getInstance(KeyStore.getDefaultType());
        } catch (GeneralSecurityException gse) {
            error("Creating an empty key store of type " + KeyStore.getDefaultType() + " failed", gse);
            return null;
        }
        boolean success = false;
        String override = System.getProperty("javax.net.ssl.keyStore");
        if (override != null) success = loadCerts(new File(override), ks);
        if (!success) {
            if (SystemVersion.isAndroid()) {
                if (SystemVersion.getAndroidVersion() >= 14) {
                    try {
                        ks.load(null, DEFAULT_KEYSTORE_PASSWORD.toCharArray());
                        success = addCerts(new File(System.getProperty("java.home"), "etc/security/cacerts"), ks) > 0;
                    } catch (IOException e) { /* ignored */ } catch (GeneralSecurityException e) { /* ignored */ }
                } else {
                    success = loadCerts(new File(System.getProperty("java.home"), "etc/security/cacerts.bks"), ks);
                }
            } else {
                success = loadCerts(new File(System.getProperty("java.home"), "lib/security/jssecacerts"), ks);
                if (!success)
                    success = loadCerts(new File(System.getProperty("java.home"), "lib/security/cacerts"), ks);
            }
        }

        if (success) {
            removeBlacklistedCerts(ks);
        } else {
            try {
                // must be initted
                ks.load(null, DEFAULT_KEYSTORE_PASSWORD.toCharArray());
            } catch (IOException e) { /* ignored */ } catch (GeneralSecurityException e) { /* ignored */ }
            error("All key store loads failed -> Loading local certificates only", null);
        }
        return ks;
    }

    /**
     * <p>Load all X509 Certs from a key store File into a KeyStore
     * Note that each call reinitializes the KeyStore.
     *
     * @param file the key store file to read, a missing file yields false
     * @param ks the key store to reinitialize and load the certs into
     * @return true if the file was loaded, false if it is missing or cannot be read
     * @since 0.8.2, moved from SSLEepGet in 0.9.9
     */
    private static boolean loadCerts(File file, KeyStore ks) {
        if (!file.exists()) return false;
        try (InputStream fis = new FileInputStream(file)) {
            // "changeit" is the default password
            ks.load(fis, DEFAULT_KEYSTORE_PASSWORD.toCharArray());
            info("Loaded certificates from " + file);
        } catch (GeneralSecurityException gse) {
            error("Loading key store " + FileUtil.displayPath(file) + " failed -> No default keys", gse);
            try {
                // not clear if null is allowed for password
                ks.load(null, DEFAULT_KEYSTORE_PASSWORD.toCharArray());
            } catch (IOException foo) { /* ignored */ } catch (GeneralSecurityException e) { /* ignored */ }
            return false;
        } catch (IOException ioe) {
            error("Loading key store " + FileUtil.displayPath(file) + " failed -> No default keys", ioe);
            try {
                ks.load(null, DEFAULT_KEYSTORE_PASSWORD.toCharArray());
            } catch (IOException foo) { /* ignored */ } catch (GeneralSecurityException e) { /* ignored */ }
            return false;
        }
        return true;
    }

    /**
     * <p>Count all X509 Certs in a key store.
     *
     * @param ks the key store
     * @return number successfully added
     * @since 0.8.2, moved from SSLEepGet in 0.9.9
     */
    public static int countCerts(KeyStore ks) {
        int count = 0;
        try {
            for (Enumeration<String> e = ks.aliases(); e.hasMoreElements(); ) {
                String alias = e.nextElement();
                if (ks.isCertificateEntry(alias)) {
                    count++;
                }
            }
        } catch (GeneralSecurityException e) { /* ignored */ }
        return count;
    }

    /**
     * <p>Validate expiration for all private key certs in a key store.
     * Use this for keystores containing selfsigned certs where the
     * user will be expected to renew an expiring cert.
     * Use this for Jetty keystores, where we aren't doing the loading ourselves.
     * <p>
     * If a cert isn't valid, it will probably cause bigger problems later when it's used.
     *
     * @param f the keystore file to read the certificates from
     * @param ksPW the keystore password, which must not be null
     * @param expiresWithin ms if cert expires within this long, we will log a warning, e.g. 180*24*60*60*1000L
     * @return true if all are good, false if we logged something
     * @since 0.9.34
     */
    public static boolean logCertExpiration(File f, String ksPW, long expiresWithin) {
        String location = FileUtil.displayPath(f);
        try (InputStream fis = new FileInputStream(f)) {
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(fis, ksPW.toCharArray());
            return logCertExpiration(ks, location, expiresWithin);
        } catch (IOException ioe) {
            error("Unable to check certificates in key store " + location, ioe);
            return false;
        } catch (GeneralSecurityException gse) {
            error("Unable to check certificates in key store " + location, gse);
            return false;
        }
    }

    /**
     * <p>The advice for a certificate that needs replacing, shared by both expiry rows.
     * <p>It used to be written out twice, once per row, and both copies ran off the page -
     * 112 and 118 columns for a finding of 76 and 74. The two options are what the reader
     * acts on, so they keep a line of their own inside the column; "you may" and "on how
     * to renew" are the parts that were spending the columns.
     *
     * @since 0.9.72+
     */
    private static final String RENEWAL_ADVICE =
            "If it is a local self-signed certificate, delete the keystore and restart, or ask for help";

    /**
     * <p>The row for a certificate still valid but close enough to its end to warn about.
     * <p>The action goes after the arrow, where the reader looks for it, which retires the
     * old second line - {@code "You should renew the certificate soon."} repeated the expiry
     * above it and said nothing the duration did not.
     *
     * @param location the key store's path, as {@link FileUtil#displayPath(File)} renders it
     * @param expiresIn how long the certificate has left, in the words the duration
     *                  formatter gives, its unit included
     * @return the row, on two lines, never null
     * @since 0.9.72+
     */
    static String expiringCertRow(String location, String expiresIn) {
        return "Certificate in key store " + location + " expires in " + expiresIn +
               " -> Renew it soon" +
               "\n* " + RENEWAL_ADVICE;
    }

    /**
     * <p>The row for a certificate already past its end, which fails the key store.
     * <p>The old wording opened on the adjective - {@code "Expired certificate in key store
     * X"} - so the two expiry rows shared no prefix and one search did not find both. As an
     * event they do, and the arrow carries the action.
     *
     * @param location the key store's path, as {@link FileUtil#displayPath(File)} renders it
     * @return the row, on two lines, never null
     * @since 0.9.72+
     */
    static String expiredCertRow(String location) {
        return "Certificate in key store " + location + " expired -> Renew it now" +
               "\n* " + RENEWAL_ADVICE;
    }

    /**
     * <p>The row for a self-signed certificate created on the reader's behalf: the name it
     * was made for, where it went, and what it does not promise.
     * <p>Three subsystems wrote this row in their own words and all three named the key
     * store by its absolute path, so the install directory and the account that owns it
     * went into every log file on the machine, and the warning under it ran to 134 columns
     * past the end of the log page. The path is now the one the reader can use from their
     * own data directory, and the warning is one line inside the column.
     *
     * @param cname the name the certificate was made for
     * @param location the key store's path, as {@link FileUtil#displayPath(File)} renders it
     * @return the row, on two lines, never null
     * @since 0.9.72+
     */
    public static String createdCertRow(String cname, String location) {
        return "Created self-signed certificate for " + cname + " -> Stored in " + location +
               "\n* It is not associated with your IP address, host name, router identity, " +
               "or destination keys";
    }

    /**
     * <p>The row for a key store that could not be created: what the reader does instead,
     * and the file their answer belongs in.
     * <p>The file used to be named by its absolute path, which spends forty columns the
     * advice needs and puts the install directory in a log the reader pastes for help.
     * "manually" became "yourself" and the sentence lost the columns the parameter names
     * take back.
     *
     * @param which the key store, named by the subsystem that wanted it
     * @param params the parameters to set by hand, joined by {@code " and "}
     * @param configFile where those parameters go, as {@link FileUtil#displayPath(File)}
     *                   renders it
     * @param note one extra line of advice, null or empty for none
     * @return the row, on two lines, or three where a note is given, never null
     * @since 0.9.72+
     */
    public static String keystoreFailedRow(String which, String params, String configFile, String note) {
        StringBuilder sb = new StringBuilder(192);
        sb.append("Failed to create ").append(which).append(" -> No certificate was stored");
        if (note != null && !note.isEmpty()) {sb.append("\n* ").append(note);}
        sb.append("\n* If you create it yourself, set ").append(params)
          .append(" in ").append(configFile);
        return sb.toString();
    }

    /**
     * <p>Validate expiration for all private key certs in a key store.
     * Use this for keystores containing selfsigned certs where the
     * user will be expected to renew an expiring cert.
     * Use this for keystores we are feeding to an SSLContext and ServerSocketFactory.
     * <p>
     * We added support for self-signed certs in 0.8.3 2011-01, with a 10-year expiration.
     * We still don't generate them by default. We don't expect anybody's
     * certs to expire until 2021.
     *
     * @param ks the key store whose private key aliases supply the certificate chains
     * @param location the path or other identifying info, for logging only
     * @param expiresWithin ms if cert expires within this long, we will log a warning, e.g. 180*24*60*60*1000L
     * @return true if all are good, false if we logged something
     * @since 0.9.34
     */
    public static boolean logCertExpiration(KeyStore ks, String location, long expiresWithin) {
        boolean rv = true;
        try {
            int count = 0;
            for (Enumeration<String> e = ks.aliases(); e.hasMoreElements(); ) {
                String alias = e.nextElement();
                if (ks.isKeyEntry(alias)) {
                    Certificate[] cs;
                    try {
                        cs = ks.getCertificateChain(alias);
                    } catch (KeyStoreException kse) {
                        error("Unable to check certificates for \"" + alias + "\" in key store " + location, kse);
                        rv = false;
                        continue;
                    }
                    for (Certificate c : cs) {
                        if (c != null && (c instanceof X509Certificate)) {
                            count++;
                            X509Certificate cert = (X509Certificate) c;
                            try {
                                cert.checkValidity();
                                long expiresIn = cert.getNotAfter().getTime() - System.currentTimeMillis();
                                if (expiresIn < expiresWithin) {
                                    Log l = I2PAppContext.getGlobalContext()
                                            .logManager()
                                            .getLog(KeyStoreUtil.class);
                                    l.logAlways(Log.WARN,
                                            expiringCertRow(location,
                                                            DataHelper.formatDuration2(expiresIn)
                                                                    .replace("&nbsp;", " ")));
                                }
                            } catch (CertificateExpiredException cee) {
                                error(expiredCertRow(location), null);
                                rv = false;
                            } catch (CertificateNotYetValidException cnyve) {
                                error("Certificate not yet valid in key store " + location, null);
                                rv = false;
                            }
                        }
                    }
                }
            }
            if (count == 0) error("No certificates found in key store " + location, null);
        } catch (GeneralSecurityException e) {
            error("Unable to check certificates in key store " + location, e);
            rv = false;
        }
        return rv;
    }

    /**
     * <p>Remove all blacklisted X509 Certs in a key store.
     *
     * @param ks the key store whose certificate entries are checked and pruned
     * @return number successfully removed
     * @since 0.9.24
     */
    private static synchronized int removeBlacklistedCerts(KeyStore ks) {
        if (SystemVersion.isAndroid()) return 0;
        List<String> toRemove = new ArrayList<>(4);
        try {
            MessageDigest md = SHA1.getInstance();
            for (Enumeration<String> e = ks.aliases(); e.hasMoreElements(); ) {
                String alias = e.nextElement();
                if (ks.isCertificateEntry(alias)) {
                    Certificate c = ks.getCertificate(alias);
                    if (c != null && (c instanceof X509Certificate)) {
                        // if (xname == null)
                        //    info("name is null, full issuer: " + xc.getIssuerX500Principal().getName());
                        byte[] enc = c.getEncoded();
                        if (enc != null) {
                            byte[] h = md.digest(enc);
                            if (_blacklist.contains(new SHA1Hash(h))) {
                                toRemove.add(alias);
                                if (!_blacklistLogged) {
                                    // should this be a logAlways?
                                    X509Certificate xc = (X509Certificate) c;
                                    BigInteger serial = xc.getSerialNumber();
                                    String cn = CertUtil.getIssuerValue(xc, "CN");
                                    String ou = CertUtil.getIssuerValue(xc, "OU");
                                    warn(
                                            "Removing a blacklisted certificate -> Alias: " + alias
                                                    + "\n* Issuer: " + cn + " * Unit: " + ou
                                                    + " * Serial: " + serial.toString(16),
                                            null);
                                }
                            }
                        } else {
                            warn("Certificate \"" + alias + "\" has no encoding -> Not checked against the blacklist",
                                 null);
                        }
                    }
                }
            }
        } catch (GeneralSecurityException e) { /* ignored */ }
        if (!toRemove.isEmpty()) {
            _blacklistLogged = true;
            for (String alias : toRemove) {
                try {
                    ks.deleteEntry(alias);
                } catch (GeneralSecurityException e) { /* ignored */ }
            }
        }
        return toRemove.size();
    }

    /**
     * <p>Load all X509 Certs from a directory and add them to the
     * trusted set of certificates in the key store
     * <p>
     * This DOES check for revocation.
     *
     * @param dir the directory containing certificate files
     * @param ks the key store to add certificates to
     * @return number successfully added
     * @since 0.8.2, moved from SSLEepGet in 0.9.9
     */
    public static int addCerts(File dir, KeyStore ks) {
        info("Searching for X509 certificates in " + dir.getAbsolutePath());
        int added = 0;
        if (dir.exists() && dir.isDirectory()) {
            File[] files = dir.listFiles();
            if (files != null) {
                CertStore cs = CertUtil.loadCRLs();
                for (int i = 0; i < files.length; i++) {
                    File f = files[i];
                    if (!f.isFile()) continue;
                    // use file name as alias
                    // https://www.sslshopper.com/ssl-converter.html
                    // No idea if all these formats can actually be read by CertificateFactory
                    String alias = f.getName().toLowerCase(Locale.US);
                    // Mac .DS_STORE
                    if (alias.startsWith(".")) continue;
                    if (alias.endsWith(".crt")
                            || alias.endsWith(".pem")
                            || alias.endsWith(".key")
                            || alias.endsWith(".der")
                            || alias.endsWith(".key")
                            || alias.endsWith(".p7b")
                            || alias.endsWith(".p7c")
                            || alias.endsWith(".pfx")
                            || alias.endsWith(".p12")
                            || alias.endsWith(".cer")) alias = alias.substring(0, alias.length() - 4);
                    boolean success = addCert(f, alias, ks, cs);
                    if (success) added++;
                }
            }
        }
        // One row for the walk. addCert() used to write two INFO rows per file,
        // and this directory is the Android trust store - about 140 files, so a
        // start-up wrote nearly 300 rows to say how many certificates loaded.
        info("Added " + added + " certificates from " + dir.getAbsolutePath());
        return added;
    }

    /**
     * <p>Load an X509 Cert from a file and add it to the
     * trusted set of certificates in the key store
     * <p>
     * This does NOT check for revocation.
     *
     * @param file the file to read the certificate from
     * @param alias the keystore entry name to store the certificate under
     * @param ks the keystore to add the certificate to
     * @return true if the certificate was read and added, false if it is revoked,
     *         expired, not yet valid, or cannot be parsed
     * @since 0.8.2, moved from SSLEepGet in 0.9.9
     */
    public static boolean addCert(File file, String alias, KeyStore ks) {
        return addCert(file, alias, ks, null);
    }

    /**
     * <p>Load an X509 Cert from a file and add it to the
     * trusted set of certificates in the key store
     * <p>
     * This DOES check for revocation, IF cs is non-null.
     *
     * @param file the file to read the certificate from
     * @param alias the keystore entry name to store the certificate under
     * @param ks the keystore to add the certificate to
     * @param cs may be null; if non-null, check for revocation
     * @return true if the certificate was read and added, false if it is revoked,
     *         expired, not yet valid, or cannot be parsed
     * @since 0.9.25
     */
    public static boolean addCert(File file, String alias, KeyStore ks, CertStore cs) {
        try {
            X509Certificate cert = CertUtil.loadCert(file);
            if (cs != null && CertUtil.isRevoked(cs, cert)) {
                error("Rejecting the certificate " + file.getAbsolutePath() + " -> It is revoked * Serial: "
                        + cert.getSerialNumber().toString(16), null);
                return false;
            }
            ks.setCertificateEntry(alias, cert);
            // One row per entry, at debug. The caller reports the total added, and
            // the issuer DN this row used to print is a CN= / OU= run that names
            // nothing a reader could act on; the file and the alias do.
            debug("Trusting X509 certificate " + file.getAbsolutePath() + " * Alias: " + alias);
        } catch (CertificateExpiredException cee) {
            warn("Rejecting the X509 certificate " + file.getAbsolutePath() + " -> It expired", cee);
            return false;
        } catch (CertificateNotYetValidException cnyve) {
            error("Rejecting the X509 certificate " + file.getAbsolutePath() + " -> It is not yet valid", cnyve);
            return false;
        } catch (GeneralSecurityException gse) {
            error("Reading the X509 certificate " + file.getAbsolutePath() + " failed", gse);
            return false;
        } catch (IOException ioe) {
            error("Reading the X509 certificate " + file.getAbsolutePath() + " failed", ioe);
            return false;
        }
        return true;
    }

    /**
     * <p>Generates a random password for the keystore.
     *
     * @return 48 base32 characters, 30 bytes of entropy
     */
    public static String randomString() {
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        // make a random 48 character password (30 * 8 / 5)
        byte[] rand = new byte[30];
        ctx.random().nextBytes(rand);
        return Base32.encode(rand);
    }

    /**
     * <p>Create a keypair and store it in the keystore at ks, creating it if necessary.
     * Use default keystore password, valid days, algorithm, and key size.
     * <p>
     * As of 0.9.35, default algorithm and size depends on cname. If it appears to be
     * a CA, it will use EC/256. Otherwise, it will use RSA/2048.
     * <p>
     * Warning, may take a long time.
     *
     * @param ks path to the keystore
     * @param alias the name of the key
     * @param cname e.g. localhost. Must be a hostname or email address. IP addresses will not be correctly encoded.
     * @param ou the organizational unit of the certificate subject, e.g. console
     * @param keyPW the key password, must be at least 6 characters
     *
     * @return true if the key was generated and stored, false if it already exists or creation failed
     * @since 0.8.3, consolidated from RouterConsoleRunner and SSLClientListenerRunner in 0.9.9
     */
    public static boolean createKeys(File ks, String alias, String cname, String ou, String keyPW) {
        final boolean isCA =
                !cname.contains("@") && !cname.endsWith(".family.i2p.net") && SigType.ECDSA_SHA256_P256.isAvailable();
        final String alg = isCA ? DEFAULT_CA_KEY_ALGORITHM : DEFAULT_KEY_ALGORITHM;
        final int sz = isCA ? DEFAULT_CA_KEY_SIZE : DEFAULT_KEY_SIZE;
        return createKeys(
                ks, DEFAULT_KEYSTORE_PASSWORD, alias, cname, null, ou, DEFAULT_KEY_VALID_DAYS, alg, sz, keyPW);
    }

    /**
     * <p>Create a keypair and store it in the keystore at ks, creating it if necessary.
     * Use default keystore password, valid days, algorithm, and key size.
     * <p>
     * As of 0.9.35, default algorithm and size depends on cname. If it appears to be
     * a CA, it will use EC/256. Otherwise, it will use RSA/2048.
     * <p>
     * Warning, may take a long time.
     *
     * @param ks path to the keystore
     * @param alias the name of the key
     * @param cname e.g. localhost. Must be a hostname or email address. IP addresses will not be correctly encoded.
     * @param altNames the Subject Alternative Names. May be null. May contain hostnames and/or IP addresses.
     *                 cname, localhost, 127.0.0.1, and ::1 will be automatically added.
     *
     * @param ou the organizational unit of the certificate subject, e.g. console
     * @param keyPW the key password, must be at least 6 characters
     *
     * @return true if the key was generated and stored, false if it already exists or creation failed
     * @since 0.9.34 added altNames param
     */
    public static boolean createKeys(
            File ks, String alias, String cname, Set<String> altNames, String ou, String keyPW) {
        final boolean isCA =
                !cname.contains("@") && !cname.endsWith(".family.i2p.net") && SigType.ECDSA_SHA256_P256.isAvailable();
        final String alg = isCA ? DEFAULT_CA_KEY_ALGORITHM : DEFAULT_KEY_ALGORITHM;
        final int sz = isCA ? DEFAULT_CA_KEY_SIZE : DEFAULT_KEY_SIZE;
        return createKeys(
                ks, DEFAULT_KEYSTORE_PASSWORD, alias, cname, altNames, ou, DEFAULT_KEY_VALID_DAYS, alg, sz, keyPW);
    }

    /**
     * <p>Create a keypair and store it in the keystore at ks, creating it if necessary.
     * <p>
     * For new code, the {@link #createKeysAndCRL} with the SigType argument is recommended over this one,
     * as it throws exceptions, and returns the certificate and CRL.
     * <p>
     * Warning, may take a long time.
     *
     * @param ks path to the keystore
     * @param ksPW the keystore password
     * @param alias the name of the key
     * @param cname e.g. localhost. Must be a hostname or email address. IP addresses will not be correctly encoded.
     * @param ou the organizational unit of the certificate subject, e.g. console
     * @param validDays e.g. 3652 (10 years)
     * @param keyAlg e.g. DSA , RSA, EC
     * @param keySize e.g. 1024
     * @param keyPW the key password, must be at least 6 characters
     *
     * @return true if the key was generated and stored, false if it already exists or creation failed
     * @since 0.8.3, consolidated from RouterConsoleRunner and SSLClientListenerRunner in 0.9.9
     */
    public static boolean createKeys(
            File ks,
            String ksPW,
            String alias,
            String cname,
            String ou,
            int validDays,
            String keyAlg,
            int keySize,
            String keyPW) {
        return createKeys(ks, ksPW, alias, cname, null, ou, validDays, keyAlg, keySize, keyPW);
    }

    /**
     * <p>Create a keypair and store it in the keystore at ks, creating it if necessary.
     * <p>
     * For new code, the createKeysAndCRL() with the SigType argument is recommended over this one,
     * as it throws exceptions, and returns the certificate and CRL.
     * <p>
     * Warning, may take a long time.
     *
     * @param ks path to the keystore
     * @param ksPW the keystore password
     * @param alias the name of the key
     * @param cname e.g. localhost. Must be a hostname or email address. IP addresses will not be correctly encoded.
     * @param altNames the Subject Alternative Names. May be null. May contain hostnames and/or IP addresses.
     *                 cname, localhost, 127.0.0.1, and ::1 will be automatically added.
     *
     * @param ou the organizational unit of the certificate subject, e.g. console
     * @param validDays e.g. 3652 (10 years)
     * @param keyAlg e.g. DSA , RSA, EC
     * @param keySize e.g. 1024
     * @param keyPW the key password, must be at least 6 characters
     *
     * @return true if the key was generated and stored, false if it already exists or creation failed
     * @since 0.9.34 added altNames param
     */
    public static boolean createKeys(
            File ks,
            String ksPW,
            String alias,
            String cname,
            Set<String> altNames,
            String ou,
            int validDays,
            String keyAlg,
            int keySize,
            String keyPW) {
        boolean useKeytool = I2PAppContext.getGlobalContext().getBooleanProperty("crypto.useExternalKeytool");
        if (useKeytool) {
            if (altNames != null) throw new IllegalArgumentException("can't do SAN in keytool");
            return createKeysCLI(ks, ksPW, alias, cname, ou, validDays, keyAlg, keySize, keyPW);
        } else {
            try {
                createKeysAndCRL(ks, ksPW, alias, cname, altNames, ou, validDays, keyAlg, keySize, keyPW);
                return true;
            } catch (GeneralSecurityException gse) {
                error("Creating the keys for " + alias + " failed", gse);
                return false;
            } catch (IOException ioe) {
                error("Creating the keys for " + alias + " failed", ioe);
                return false;
            }
        }
    }

    /**
     * <p>New way - Native Java, does not call out to keytool.
     * Create a keypair and store it in the keystore at ks, creating it if necessary.
     * <p>
     * This returns the public key, private key, certificate, and CRL in an array.
     * All of these are Java classes. Keys may be converted to I2P classes with {@link SigUtil}.
     * The private key and selfsigned cert are stored in the keystore.
     * The public key may be derived from the private key with
     * {@link net.i2p.crypto.KeyGenerator#getSigningPublicKey}.
     * The public key certificate may be stored separately with
     * {@link net.i2p.crypto.CertUtil#saveCert} if desired.
     * The CRL is not stored by this method, store it with
     * {@link net.i2p.crypto.CertUtil#saveCRL} or {@link net.i2p.crypto.CertUtil#exportCRL} if desired.
     * <p>
     * Throws on all errors.
     * Warning, may take a long time.
     *
     * @param ks path to the keystore
     * @param ksPW the keystore password
     * @param alias the name of the key
     * @param cname e.g. localhost. Must be a hostname or email address. IP addresses will not be correctly encoded.
     * @param ou the organizational unit of the certificate subject, e.g. console
     * @param validDays e.g. 3652 (10 years)
     * @param keyAlg e.g. DSA , RSA, EC
     * @param keySize e.g. 1024
     * @param keyPW the key password, must be at least 6 characters
     * @return all you need:
     * rv[0] is a Java PublicKey
     * rv[1] is a Java PrivateKey
     * rv[2] is a Java X509Certificate
     * rv[3] is a Java X509CRL
     *
     * @throws GeneralSecurityException if the keyAlg and keySize pair is not supported,
     * or the keypair, certificate, or CRL cannot be generated or stored
     * @throws IOException if the directory holding the keystore cannot be created,
     * or the keystore cannot be written
     * @since 0.9.25
     */
    public static Object[] createKeysAndCRL(
            File ks,
            String ksPW,
            String alias,
            String cname,
            String ou,
            int validDays,
            String keyAlg,
            int keySize,
            String keyPW)
            throws GeneralSecurityException, IOException {
        return createKeysAndCRL(ks, ksPW, alias, cname, null, ou, validDays, keyAlg, keySize, keyPW);
    }

    /**
     * <p>New way - Native Java, does not call out to keytool.
     * Create a keypair and store it in the keystore at ks, creating it if necessary.
     * <p>
     * This returns the public key, private key, certificate, and CRL in an array.
     * All of these are Java classes. Keys may be converted to I2P classes with SigUtil.
     * The private key and selfsigned cert are stored in the keystore.
     * The public key may be derived from the private key with
     * {@link net.i2p.crypto.KeyGenerator#getSigningPublicKey}.
     * The public key certificate may be stored separately with
     * {@link net.i2p.crypto.CertUtil#saveCert} if desired.
     * The CRL is not stored by this method, store it with
     * {@link net.i2p.crypto.CertUtil#saveCRL} or {@link net.i2p.crypto.CertUtil#exportCRL} if desired.
     * <p>
     * Throws on all errors.
     * Warning, may take a long time.
     *
     * @param ks path to the keystore
     * @param ksPW the keystore password
     * @param alias the name of the key
     * @param cname e.g. localhost. Must be a hostname or email address. IP addresses will not be correctly encoded.
     * @param altNames the Subject Alternative Names. May be null. May contain hostnames and/or IP addresses.
     * cname, localhost, 127.0.0.1, and ::1 will be automatically added.
     *
     * @param ou the organizational unit of the certificate subject, e.g. console
     * @param validDays e.g. 3652 (10 years)
     * @param keyAlg e.g. DSA , RSA, EC
     * @param keySize e.g. 1024
     * @param keyPW the key password, must be at least 6 characters
     * @return all you need:
     * rv[0] is a Java PublicKey
     * rv[1] is a Java PrivateKey
     * rv[2] is a Java X509Certificate
     * rv[3] is a Java X509CRL
     *
     * @throws GeneralSecurityException if the keyAlg and keySize pair is not supported,
     * or the keypair, certificate, or CRL cannot be generated or stored
     * @throws IOException if the directory holding the keystore cannot be created,
     * or the keystore cannot be written
     * @since 0.9.34 added altNames param
     */
    public static Object[] createKeysAndCRL(
            File ks,
            String ksPW,
            String alias,
            String cname,
            Set<String> altNames,
            String ou,
            int validDays,
            String keyAlg,
            int keySize,
            String keyPW)
            throws GeneralSecurityException, IOException {
        String algoName = getSigAlg(keySize, keyAlg);
        SigType type = null;
        for (SigType t : EnumSet.allOf(SigType.class)) {
            if (t.getAlgorithmName().equals(algoName)) {
                type = t;
                break;
            }
        }
        if (type == null) throw new GeneralSecurityException("Unsupported algorithm/size: " + keyAlg + '/' + keySize);
        return createKeysAndCRL(ks, ksPW, alias, cname, altNames, ou, validDays, type, keyPW);
    }

    /**
     * <p>New way - Native Java, does not call out to keytool.
     * Create a keypair and store it in the keystore at ks, creating it if necessary.
     * <p>
     * This returns the public key, private key, certificate, and CRL in an array.
     * All of these are Java classes. Keys may be converted to I2P classes with SigUtil.
     * The private key and selfsigned cert are stored in the keystore.
     * The public key may be derived from the private key with
     * {@link net.i2p.crypto.KeyGenerator#getSigningPublicKey}.
     * The public key certificate may be stored separately with
     * {@link net.i2p.crypto.CertUtil#saveCert} if desired.
     * The CRL is not stored by this method, store it with
     * {@link net.i2p.crypto.CertUtil#saveCRL} or {@link net.i2p.crypto.CertUtil#exportCRL} if desired.
     * <p>
     * Throws on all errors.
     * Warning, may take a long time.
     *
     * @param ks path to the keystore
     * @param ksPW the keystore password
     * @param alias the name of the key
     * @param cname e.g. localhost. Must be a hostname or email address. IP addresses will not be correctly encoded.
     * @param ou the organizational unit of the certificate subject, e.g. console
     * @param validDays e.g. 3652 (10 years)
     * @param type the signature algorithm to generate the keypair for
     * @param keyPW the key password, must be at least 6 characters
     * @return all you need:
     * rv[0] is a Java PublicKey
     * rv[1] is a Java PrivateKey
     * rv[2] is a Java X509Certificate
     * rv[3] is a Java X509CRL
     *
     * @throws GeneralSecurityException if the keystore cannot be created or opened, the password is wrong,
     * or the key entry cannot be stored
     * @throws IOException if the keystore cannot be read or written
     * @since 0.9.25
     */
    public static Object[] createKeysAndCRL(
            File ks, String ksPW, String alias, String cname, String ou, int validDays, SigType type, String keyPW)
            throws GeneralSecurityException, IOException {
        return createKeysAndCRL(ks, ksPW, alias, cname, null, ou, validDays, type, keyPW);
    }

    /**
     * <p>New way - Native Java, does not call out to keytool.
     * Create a keypair and store it in the keystore at ks, creating it if necessary.
     * <p>
     * This returns the public key, private key, certificate, and CRL in an array.
     * All of these are Java classes. Keys may be converted to I2P classes with SigUtil.
     * The private key and selfsigned cert are stored in the keystore.
     * The public key may be derived from the private key with
     * {@link net.i2p.crypto.KeyGenerator#getSigningPublicKey}.
     * The public key certificate may be stored separately with
     * {@link net.i2p.crypto.CertUtil#saveCert} if desired.
     * The CRL is not stored by this method, store it with
     * {@link net.i2p.crypto.CertUtil#saveCRL} or {@link net.i2p.crypto.CertUtil#exportCRL} if desired.
     * <p>
     * Throws on all errors.
     * Warning, may take a long time.
     *
     * @param ks path to the keystore
     * @param ksPW the keystore password
     * @param alias the name of the key
     * @param cname e.g. localhost. Must be a hostname or email address. IP addresses will not be correctly encoded.
     * @param altNames the Subject Alternative Names. May be null. May contain hostnames and/or IP addresses.
     * cname, localhost, 127.0.0.1, and ::1 will be automatically added.
     *
     * @param ou the organizational unit of the certificate subject, e.g. console
     * @param validDays e.g. 3652 (10 years)
     * @param type the signature algorithm to generate the keypair for
     * @param keyPW the key password, must be at least 6 characters
     * @return all you need:
     * rv[0] is a Java PublicKey
     * rv[1] is a Java PrivateKey
     * rv[2] is a Java X509Certificate
     * rv[3] is a Java X509CRL
     *
     * @throws GeneralSecurityException if the keypair, certificate, or CRL cannot be
     * generated, or the private key or certificate chain cannot be stored
     * @throws IOException if the directory holding the keystore cannot be created,
     * or the keystore cannot be written
     * @since 0.9.34 added altNames param
     */
    public static Object[] createKeysAndCRL(
            File ks,
            String ksPW,
            String alias,
            String cname,
            Set<String> altNames,
            String ou,
            int validDays,
            SigType type,
            String keyPW)
            throws GeneralSecurityException, IOException {
        File dir = ks.getParentFile();
        if (dir != null && !dir.exists()) {
            File sdir = new SecureDirectory(dir.getAbsolutePath());
            if (!sdir.mkdirs()) throw new IOException("Can't create directory " + dir);
        }
        Object[] rv = SelfSignedGenerator.generate(
                cname, altNames, ou, "I2P", "I2P Anonymous Network", null, null, validDays, type);
        PrivateKey jpriv = (PrivateKey) rv[1];
        X509Certificate cert = (X509Certificate) rv[2];
        List<X509Certificate> certs = Collections.singletonList(cert);
        storePrivateKey(ks, ksPW, alias, keyPW, jpriv, certs);
        return rv;
    }

    /** <p>Env var names used by createKeysCLI() to pass passwords to keytool via :env. */
    private static final String STOREPASS_ENV = "I2P_KEYSTORE_STOREPASS";
    /** <p>Environment variable holding the keystore password. */
    private static final String KEYPASS_ENV = "I2P_KEYSTORE_KEYPASS";

    /**
     * <p>Build a child-process environment array: the current process
     * environment plus the two given entries.
     *
     * @param key1 name of the first extra environment variable
     * @param val1 value of the first extra environment variable
     * @param key2 name of the second extra environment variable
     * @param val2 value of the second extra environment variable
     * @return an array of KEY=VALUE strings for ProcessBuilder, never null
     */
    private static String[] buildEnv(String key1, String val1, String key2, String val2) {
        Map<String, String> env = System.getenv();
        String[] envp = new String[env.size() + 2];
        int i = 0;
        for (Map.Entry<String, String> e : env.entrySet())
            envp[i++] = e.getKey() + '=' + e.getValue();
        envp[i++] = key1 + '=' + val1;
        envp[i] = key2 + '=' + val2;
        return envp;
    }

    /**
     * <p>OLD way - keytool
     * Create a keypair and store it in the keystore at ks, creating it if necessary.
     * <p>
     * Warning, may take a long time.
     *
     * @param ks path to the keystore
     * @param ksPW the keystore password
     * @param alias the name of the key
     * @param cname e.g. randomstuff.console.i2p.net
     * @param ou the organizational unit of the certificate subject, e.g. console
     * @param validDays e.g. 3652 (10 years)
     * @param keyAlg e.g. DSA , RSA, EC
     * @param keySize e.g. 1024
     * @param keyPW the key password, must be at least 6 characters
     *
     * @return true if the key was generated and stored, false if it already exists or creation failed
     * @since 0.8.3, consolidated from RouterConsoleRunner and SSLClientListenerRunner in 0.9.9
     */
    private static boolean createKeysCLI(
            File ks,
            String ksPW,
            String alias,
            String cname,
            String ou,
            int validDays,
            String keyAlg,
            int keySize,
            String keyPW) {
        if (ks.exists()) {
            try {
                if (getCert(ks, ksPW, alias) != null) {
                    error("Not overwriting key " + alias + " -> A certificate for it already exists * Key store: " + ks,
                          null);
                    return false;
                }
            } catch (IOException e) {
                error("Not overwriting key " + alias + " -> Checking the existing certificate failed * Key store: " + ks,
                      e);
                return false;
            } catch (GeneralSecurityException e) {
                error("Not overwriting key " + alias
                      + " -> Checking the existing certificate failed * Key store: " + ks, e);
                return false;
            }
        } else {
            File dir = ks.getParentFile();
            if (dir != null && !dir.exists()) {
                File sdir = new SecureDirectory(dir.getAbsolutePath());
                if (!sdir.mkdir()) {
                    error("Creating the directory " + dir + " failed", null);
                    return false;
                }
            }
        }
        String keytool = (new File(System.getProperty("java.home"), "bin/keytool")).getAbsolutePath();
        List<String> a = new ArrayList<>(32);
        a.add(keytool);
        a.add("-genkey"); // -genkeypair preferred in newer keytools, but this works with more
        // a.add("-v");         // verbose, gives you a stack trace on exception
        a.add("-storetype");
        a.add(KeyStore.getDefaultType());
        a.add("-keystore");
        a.add(ks.getAbsolutePath());
        a.add("-storepass:env");
        a.add(STOREPASS_ENV);
        a.add("-alias");
        a.add(alias);
        a.add("-dname");
        a.add("CN=" + cname + ",OU=" + ou + ",O=I2P Anonymous Network,L=XX,ST=XX,C=XX");
        a.add("-validity");
        a.add(Integer.toString(validDays)); // 10 years
        a.add("-keyalg");
        a.add(keyAlg);
        a.add("-sigalg");
        a.add(getSigAlg(keySize, keyAlg));
        a.add("-keysize");
        a.add(Integer.toString(keySize));
        a.add("-keypass:env");
        a.add(KEYPASS_ENV);
        if (keyAlg.equals("Ed") || keyAlg.equals("EdDSA") || keyAlg.equals("ElGamal")) {
            File f = I2PAppContext.getGlobalContext().getLibDir();
            f = new File(f, "i2p.jar");
            // providerpath is not in the man page; see keytool -genkey -help
            a.add("-providerpath");
            a.add(f.getAbsolutePath());
            a.add("-providerclass");
            a.add("net.i2p.crypto.provider.I2PProvider");
        }
        String[] args = a.toArray(new String[a.size()]);
        // Pass the passwords via the environment (keytool :env, JDK 8u151+)
        // so they never appear in the process list or the debug log.
        String[] envp = buildEnv(STOREPASS_ENV, ksPW, KEYPASS_ENV, keyPW);
        boolean success = (new ShellCommand()).executeSilentAndWaitTimed(args, envp, 240);
        if (!success) {
            // keytool from before JDK 8u151 does not understand :env.
            // Retry the old way (password visible in the process list) so
            // behavior on ancient JDKs is unchanged.
            List<String> legacy = new ArrayList<>(a.size());
            for (int i = 0; i < a.size(); i++) {
                String s = a.get(i);
                if (s.equals("-storepass:env")) {
                    legacy.add("-storepass");
                    legacy.add(ksPW);
                    i++;
                } else if (s.equals("-keypass:env")) {
                    legacy.add("-keypass");
                    legacy.add(keyPW);
                    i++;
                } else {
                    legacy.add(s);
                }
            }
            success = (new ShellCommand()).executeSilentAndWaitTimed(legacy.toArray(new String[legacy.size()]), 240);
        }
        if (success) {
            success = ks.exists();
            if (!success) {
                error("Key generation left no key store file: " + ks, null);
            } else {
                try {
                    success = getPrivateKey(ks, ksPW, alias, keyPW) != null;
                    if (!success)
                        error("Key generation left no private key for " + alias + " in " + ks, null);
                } catch (IOException e) {
                    error("Reading back the generated private key for " + alias
                          + " failed * Key store: " + ks, e);
                    success = false;
                } catch (GeneralSecurityException e) {
                    error("Reading back the generated private key for " + alias
                          + " failed * Key store: " + ks, e);
                    success = false;
                }
            }
        } else {
            // keytool itself failed, so the command line is the finding. It used
            // to print for every failure below as well, adding a second row that
            // named no reason for a run that had already reported one.
            StringBuilder buf = new StringBuilder(256);
            for (int i = 0; i < args.length; i++) {
                buf.append('"').append(args[i]).append("\" ");
            }
            error("Generating the keys with keytool failed\n* Command: " + buf, null);
        }
        if (success) {
            SecureFileOutputStream.setPerms(ks);
            info("Created self-signed certificate for " + cname + " in key store " + FileUtil.displayPath(ks));
        }
        return success;
    }

    /**
     * <p>Picks the signature algorithm for a key.
     *
     * @param size the key size, in bits
     * @param keyalg the key algorithm name
     * @return the signature algorithm to use
     */
    private static String getSigAlg(int size, String keyalg) {
        if (keyalg.equals("EC")) keyalg = "ECDSA";
        else if (keyalg.equals("Ed")) keyalg = "EdDSA";
        String hash;
        if (keyalg.equals("ECDSA")) {
            if (size <= 256) hash = "SHA256";
            else if (size <= 384) hash = "SHA384";
            else hash = "SHA512";
        } else if (keyalg.equals("EdDSA")) {
            hash = "SHA512";
        } else {
            if (size <= 1024) hash = "SHA1";
            else if (size <= 2048) hash = "SHA256";
            else if (size <= 3072) hash = "SHA384";
            else hash = "SHA512";
        }
        return hash + "with" + keyalg;
    }

    /**
     * <p>Get a private key out of a keystore.
     *
     * @param ks path to the keystore
     * @param ksPW the keystore password, may be null
     * @param alias the name of the key
     * @param keyPW the key password, must be at least 6 characters
     * @return the key or null if not found
     * @throws GeneralSecurityException if the keystore cannot be opened, the password is wrong,
     * or the JCE provider rejects the keystore type
     * @throws IOException if the keystore file cannot be read
     */
    public static PrivateKey getPrivateKey(File ks, String ksPW, String alias, String keyPW)
            throws GeneralSecurityException, IOException {
        try (InputStream fis = new FileInputStream(ks)) {
            KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
            char[] pwchars = ksPW != null ? ksPW.toCharArray() : null;
            keyStore.load(fis, pwchars);
            char[] keypwchars = keyPW.toCharArray();
            return (PrivateKey) keyStore.getKey(alias, keypwchars);
        } catch (ProviderException pe) {
            // PE is unchecked
            throw new GeneralSecurityException(pe);
        }
    }

    /**
     * <p>Export the private key and certificate chain (if any) out of a keystore.
     * Does NOT close the output stream. Throws on all errors.
     *
     * @param ks path to the keystore
     * @param ksPW the keystore password, may be null
     * @param alias the name of the key
     * @param keyPW the key password, must be at least 6 characters
     * @param out the stream to write the key and chain to; not closed by this method
     * @throws GeneralSecurityException if the keystore cannot be opened, the password is wrong,
     *                                  or no private key is stored under the alias
     * @throws IOException if the keystore file cannot be read or the output stream cannot be written
     * @since 0.9.25
     */
    public static void exportPrivateKey(File ks, String ksPW, String alias, String keyPW, OutputStream out)
            throws GeneralSecurityException, IOException {
        try (InputStream fis = new FileInputStream(ks)) {
            KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
            char[] pwchars = ksPW != null ? ksPW.toCharArray() : null;
            keyStore.load(fis, pwchars);
            char[] keypwchars = keyPW.toCharArray();
            PrivateKey pk = (PrivateKey) keyStore.getKey(alias, keypwchars);
            if (pk == null) throw new GeneralSecurityException("private key not found: " + alias);
            Certificate[] certs = keyStore.getCertificateChain(alias);
            CertUtil.exportPrivateKey(pk, certs, out);
        } catch (ProviderException pe) {
            // PE is unchecked
            throw new GeneralSecurityException(pe);
        }
    }

    /**
     * <p>Renew the the private key certificate in a keystore.
     * Closes the input and output streams. Throws on all errors.
     *
     * @param ks path to the keystore
     * @param ksPW the keystore password, may be null
     * @param alias the name of the key, or null to get the first one in keystore
     * @param keyPW the key password, must be at least 6 characters
     * @param validDays new cert to expire this many days from now
     * @return the new certificate
     * @throws GeneralSecurityException if the keystore cannot be opened, the password is wrong,
     *                                  no private key is stored under the alias, the cert chain length is not 1,
     *                                  or the renewed certificate cannot be generated or stored
     * @throws IOException if the keystore file cannot be read or written
     * @since 0.9.34
     */
    public static X509Certificate renewPrivateKeyCertificate(
            File ks, String ksPW, String alias, String keyPW, int validDays)
            throws GeneralSecurityException, IOException {
        try {
            KeyStore keyStore;
            char[] pwchars;
            try (InputStream fis = new FileInputStream(ks)) {
                keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
                pwchars = ksPW != null ? ksPW.toCharArray() : null;
                keyStore.load(fis, pwchars);
            }
            char[] keypwchars = keyPW.toCharArray();
            if (alias == null) {
                Enumeration<String> e = keyStore.aliases();
                if (e.hasMoreElements()) alias = e.nextElement();
                if (alias == null) throw new GeneralSecurityException("no private keys found");
            }
            PrivateKey pk = (PrivateKey) keyStore.getKey(alias, keypwchars);
            if (pk == null) throw new GeneralSecurityException("private key not found: " + alias);
            Certificate[] certs = keyStore.getCertificateChain(alias);
            if (certs.length != 1) throw new GeneralSecurityException("Bad cert chain length");
            X509Certificate cert = (X509Certificate) certs[0];
            Object[] rv = SelfSignedGenerator.renew(cert, pk, validDays);
            cert = (X509Certificate) rv[2];
            certs[0] = cert;
            keyStore.setKeyEntry(alias, pk, keypwchars, certs);
            try (OutputStream fos = new SecureFileOutputStream(ks)) {
                keyStore.store(fos, pwchars);
            }
            return cert;
        } catch (ProviderException pe) {
            // PE is unchecked
            throw new GeneralSecurityException(pe);
        }
    }

    /**
     * <p>Import the private key and certificate chain to a keystore.
     * Keystore will be created if it does not exist.
     * Private key MUST be first in the stream.
     * Closes the stream. Throws on all errors.
     *
     * @param ks path to the keystore
     * @param ksPW the keystore password, may be null
     * @param alias the name of the key. If null, will be taken from the Subject CN
     *              of the first certificate in the chain.
     *
     * @param keyPW the key password, must be at least 6 characters
     * @param in the stream to read the key and chain from; closed by this method
     * @return the alias as specified or extracted
     * @throws GeneralSecurityException if the keystore cannot be created or opened, the password is wrong,
     *                                  alias is null and no certificate in the chain carries a Subject CN, or the JCE provider
     *                                  rejects the keystore type
     * @throws IOException if the input stream cannot be read or the keystore cannot be written
     * @since 0.9.25
     */
    public static String importPrivateKey(File ks, String ksPW, String alias, String keyPW, InputStream in)
            throws GeneralSecurityException, IOException {
        try {
            KeyStore keyStore = createKeyStore(ks, ksPW);
            PrivateKey pk = CertUtil.loadPrivateKey(in);
            List<X509Certificate> certs = CertUtil.loadCerts(in);
            if (alias == null) {
                alias = CertUtil.getSubjectValue(certs.get(0), "CN");
                if (alias == null) throw new GeneralSecurityException("no alias specified and no Subject CN in cert");
                if (alias.endsWith(".family.i2p.net") && alias.length() > ".family.i2p.net".length())
                    alias = alias.substring(0, ".family.i2p.net".length());
            }
            keyStore.setKeyEntry(alias, pk, keyPW.toCharArray(), certs.toArray(new Certificate[certs.size()]));
            char[] pwchars = ksPW != null ? ksPW.toCharArray() : null;
            try (OutputStream fos = new SecureFileOutputStream(ks)) {
                keyStore.store(fos, pwchars);
            }
            return alias;
        } catch (ProviderException pe) {
            // PE is unchecked
            throw new GeneralSecurityException(pe);
        } finally {
            try {
                in.close();
            } catch (IOException ioe) { /* ignored */ }
        }
    }

    /**
     * <p>Import the private key and certificate chain to a keystore.
     * Keystore will be created if it does not exist.
     * Private key MUST be first in the stream.
     * Closes the stream. Throws on all errors.
     *
     * @param ks path to the keystore
     * @param ksPW the keystore password, may be null
     * @param alias the name of the key, non-null.
     * @param keyPW the key password, must be at least 6 characters
     * @param pk the private key to store
     * @param certs the certificate chain for the key, stored in the order given
     * @throws GeneralSecurityException if the keystore cannot be created or opened, the password is wrong,
     *                                  or the key entry cannot be stored
     * @throws IOException if the keystore cannot be written
     * @since 0.9.25
     */
    public static void storePrivateKey(
            File ks, String ksPW, String alias, String keyPW, PrivateKey pk, List<X509Certificate> certs)
            throws GeneralSecurityException, IOException {
        try {
            KeyStore keyStore = createKeyStore(ks, ksPW);
            keyStore.setKeyEntry(alias, pk, keyPW.toCharArray(), certs.toArray(new Certificate[certs.size()]));
            char[] pwchars = ksPW != null ? ksPW.toCharArray() : null;
            try (OutputStream fos = new SecureFileOutputStream(ks)) {
                keyStore.store(fos, pwchars);
            }
        } catch (ProviderException pe) {
            // PE is unchecked
            throw new GeneralSecurityException(pe);
        }
    }

    /**
     * <p>Get a cert out of a keystore.
     *
     * @param ks path to the keystore
     * @param ksPW the keystore password, may be null
     * @param alias the name of the key
     * @return the certificate or null if not found
     * @throws GeneralSecurityException if the keystore cannot be opened, the password is wrong,
     * or the JCE provider rejects the keystore type
     * @throws IOException if the keystore file cannot be read
     */
    public static Certificate getCert(File ks, String ksPW, String alias) throws GeneralSecurityException, IOException {
        try (InputStream fis = new FileInputStream(ks)) {
            KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
            char[] pwchars = ksPW != null ? ksPW.toCharArray() : null;
            keyStore.load(fis, pwchars);
            return keyStore.getCertificate(alias);
        }
    }

    /**
     * <p>Pull the cert back OUT of the keystore and save it in Base64-encoded X.509 format
     * so the clients can get to it.
     *
     * @param ks path to the keystore
     * @param ksPW the keystore password, may be null
     * @param alias the name of the key
     * @param certFile the file to write the Base64-encoded certificate to
     * @return true if the certificate was written, false if the alias was not found
     *         or the file could not be written
     * @since 0.8.3 moved from SSLClientListenerRunner in 0.9.9
     */
    public static boolean exportCert(File ks, String ksPW, String alias, File certFile) {
        try {
            Certificate cert = getCert(ks, ksPW, alias);
            if (cert != null) return CertUtil.saveCert(cert, certFile);
        } catch (GeneralSecurityException gse) {
            error("Exporting the certificate to " + certFile + " failed", gse);
        } catch (IOException ioe) {
            error("Exporting the certificate to " + certFile + " failed", ioe);
        }
        return false;
    }

    /**
     * <p>Logs a per-entry detail for the tool, below the level that reaches a
     * default log, so a directory walk of the trust store stays one row.
     *
     * @param msg the text to print
     * @since 0.9.72+
     */
    private static void debug(String msg) {
        log(I2PAppContext.getGlobalContext(), Log.DEBUG, msg, null);
    }

    /**
     * <p>Prints an informational line for the tool.
     *
     * @param msg the text to print
     */
    private static void info(String msg) {
        log(I2PAppContext.getGlobalContext(), Log.INFO, msg, null);
    }

    /**
     * <p>Log a keystore warning.
     *
     * @param msg the warning message
     * @param t the related exception, or null if there is none
     * @since 0.9.17
     */
    private static void warn(String msg, Throwable t) {
        log(I2PAppContext.getGlobalContext(), Log.WARN, msg, t);
    }

    /**
     * <p>Prints an error line for the tool.
     *
     * @param msg the text to print
     * @param t the cause, null if none
     */
    private static void error(String msg, Throwable t) {
        log(I2PAppContext.getGlobalContext(), Log.ERROR, msg, t);
    }

    /**
     * <p>Writes one entry to the router log.
     *
     * @param ctx the app context, null for the console only
     * @param level the log level
     * @param msg the text to log
     * @param t the cause, null if none
     */
    private static void log(I2PAppContext ctx, int level, String msg, Throwable t) {
        if (level >= Log.WARN && !ctx.isRouterContext()) {
            System.out.println(msg);
            if (t != null) t.printStackTrace();
        }
        Log l = ctx.logManager().getLog(KeyStoreUtil.class);
        l.log(level, msg, t);
    }

    /**
     * <pre>
     * Usage: KeyStoreUtil system (loads from system keystore)
     * KeyStoreUtil foo.ks (loads from system keystore, and from foo.ks keystore if exists, else creates empty)
     * KeyStoreUtil import file.ks file.key alias keypw (imports private key from file to keystore)
     * KeyStoreUtil export file.ks alias keypw (exports private key from keystore)
     * KeyStoreUtil keygen file.ks alias keypw (create keypair in keystore)
     * KeyStoreUtil keygen2 file.ks alias keypw (create keypair using I2PProvider)
     * </pre>
     *
     * @param args the command name followed by its arguments; an empty array prints the usage
     */
    public static void main(String[] args) {
        if (args.length <= 0) {
            usage();
            return;
        }
        try {
            if ("import".equals(args[0])) {
                testImport(args);
                return;
            }
            if ("export".equals(args[0])) {
                testExport(args);
                return;
            }
            if ("keygen".equals(args[0])) {
                testKeygen(args);
                return;
            }
            if ("keygen2".equals(args[0])) {
                testKeygen2(args);
                return;
            }
            if ("list".equals(args[0])) {
                listKeys(args);
                return;
            }
            if ("create".equals(args[0])) {
                File ksf = (args.length == 2) ? new File(args[1]) : null;
                if (ksf != null && !ksf.exists()) {
                    createKeyStore(ksf, DEFAULT_KEYSTORE_PASSWORD);
                    System.out.println("Created empty keystore " + ksf);
                } else {
                    usage();
                }
                return;
            }
            File ksf = new File(args[0]);
            if ("system".equals(args[0]) || ksf.isFile()) {
                KeyStore ks = loadSystemKeyStore();
                if (ks != null) {
                    System.out.println("Loaded system keystore");
                    int count = countCerts(ks);
                    System.out.println("Found " + count + " certs");
                    if (ksf != null && ksf.isDirectory()) {
                        count = addCerts(ksf, ks);
                        System.out.println("Found " + count + " certs in " + ksf);
                        if (count > 0) {
                            // rerun blacklist as a test
                            _blacklistLogged = false;
                            count = removeBlacklistedCerts(ks);
                            if (count > 0) System.out.println("Found " + count + " blacklisted certs in " + ksf);
                        }
                    }
                } else {
                    System.out.println("FAIL");
                }
                return;
            }
            usage();
        } catch (Exception e) {
            e.printStackTrace();
            usage();
        }
    }

    /** <p>Prints the command line usage text. */
    private static void usage() {
        System.err.println("Usage: KeyStoreUtil create keystore.ks (create empty keystore)\n"
                + "       KeyStoreUtil export keystore.ks alias keypw (exports private key from keystore)\n"
                + "       KeyStoreUtil import keystore.ks file.key alias keypw (imports private key from file to"
                + " keystore)\n"
                + "       KeyStoreUtil keygen keystore.ks alias keypw (create keypair in keystore)\n"
                + "       KeyStoreUtil keygen2 keystore.ks alias keypw (create keypair using I2PProvider)\n"
                + "       KeyStoreUtil list keystore.ks (list contents)\n"
                + "       KeyStoreUtil system (loads from system keystore)\n"
                + "       KeyStoreUtil keystore.ks (loads from system keystore and from keystore.ks)");
    }

    /**
     * <p>Runs the import test command.
     *
     * @param args the command line arguments
     * @throws Exception if the import fails
     */
    private static void testImport(String[] args) throws Exception {
        File ksf = new File(args[1]);
        InputStream in = new FileInputStream(args[2]);
        String alias = args[3];
        String pw = args[4];
        importPrivateKey(ksf, DEFAULT_KEYSTORE_PASSWORD, alias, pw, in);
    }

    /**
     * <p>Runs the export test command.
     *
     * @param args the command line arguments
     * @throws Exception if the export fails
     */
    private static void testExport(String[] args) throws Exception {
        if (args.length != 4) {
            usage();
            System.exit(1);
        }
        File ksf = new File(args[1]);
        String alias = args[2];
        String pw = args[3];
        exportPrivateKey(ksf, DEFAULT_KEYSTORE_PASSWORD, alias, pw, System.out);
    }

    /**
     * <p>Runs the key generation test command.
     *
     * @param args the command line arguments
     */
    private static void testKeygen(String[] args) {
        File ksf = new File(args[1]);
        String alias = args[2];
        String pw = args[3];
        boolean ok = createKeys(
                ksf,
                DEFAULT_KEYSTORE_PASSWORD,
                alias + "-EC",
                "test cname",
                "test ou",
                DEFAULT_KEY_VALID_DAYS,
                "EC",
                256,
                pw);
        System.out.println("EC genkey ok? " + ok);
        ok = createKeys(
                ksf,
                DEFAULT_KEYSTORE_PASSWORD,
                alias + "-DSA",
                "test cname",
                "test ou",
                DEFAULT_KEY_VALID_DAYS,
                "DSA",
                1024,
                pw);
        System.out.println("DSA genkey ok? " + ok);
        ok = createKeys(
                ksf,
                DEFAULT_KEYSTORE_PASSWORD,
                alias + "-RSA",
                "test cname",
                "test ou",
                DEFAULT_KEY_VALID_DAYS,
                "RSA",
                4096,
                pw);
        System.out.println("RSA genkey ok? " + ok);
        ok = createKeys(
                ksf,
                DEFAULT_KEYSTORE_PASSWORD,
                alias + "-EdDSA",
                "test cname",
                "test ou",
                DEFAULT_KEY_VALID_DAYS,
                "EdDSA",
                256,
                pw);
        System.out.println("EdDSA genkey ok? " + ok);
    }

    /**
     * <p>Runs the second key generation test.
     *
     * @param args the command line arguments
     * @throws Exception if the generation fails
     */
    private static void testKeygen2(String[] args) throws Exception {
        // keygen test using the I2PProvider
        SigType type = SigType.EdDSA_SHA512_Ed25519;
        KeyPairGenerator kpg = KeyPairGenerator.getInstance(
                type.getBaseAlgorithm().getName());
        kpg.initialize(type.getParams());
        KeyPair kp = kpg.generateKeyPair();
        PublicKey jpub = kp.getPublic();
        PrivateKey jpriv = kp.getPrivate();

        System.out.println("Encoded private key:");
        System.out.println(net.i2p.util.HexDump.dump(jpriv.getEncoded()));
        System.out.println("Encoded public key:");
        System.out.println(net.i2p.util.HexDump.dump(jpub.getEncoded()));

        Signature jsig = Signature.getInstance(type.getAlgorithmName());
        jsig.initSign(jpriv);
        byte[] data = new byte[111];
        net.i2p.util.RandomSource.getInstance().nextBytes(data);
        jsig.update(data);
        byte[] bsig = jsig.sign();
        System.out.println("Encoded signature:");
        System.out.println(net.i2p.util.HexDump.dump(bsig));
        jsig.initVerify(jpub);
        jsig.update(data);
        boolean ok = jsig.verify(bsig);
        System.out.println("verify passed? " + ok);

        net.i2p.data.Signature sig = SigUtil.fromJavaSig(bsig, type);
        System.out.println("Signature test: " + sig);
    }

    /**
     * <p>Lists the keys in the keystore.
     *
     * @param args the command line arguments
     */
    private static void listKeys(String[] args) {
        if (args.length != 2) {
            usage();
            System.exit(1);
        }
        File ksf = new File(args[1]);
        if (ksf.exists()) {
            try (InputStream fis = new FileInputStream(ksf)) {
                KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
                ks.load(fis, DEFAULT_KEYSTORE_PASSWORD.toCharArray());
                System.out.println("Certificates:");
                for (Enumeration<String> e = ks.aliases(); e.hasMoreElements(); ) {
                    String alias = e.nextElement();
                    if (ks.isCertificateEntry(alias)) System.out.println(alias);
                }
                System.out.println("\nPrivate keys:");
                for (Enumeration<String> e = ks.aliases(); e.hasMoreElements(); ) {
                    String alias = e.nextElement();
                    if (ks.isKeyEntry(alias)) System.out.println(alias);
                }
            } catch (IOException ioe) {
                error("Unable to get certificates in key store " + ksf, ioe);
            } catch (GeneralSecurityException gse) {
                error("Unable to get certificates in key store " + ksf, gse);
            }
        } else {
            System.err.println("Keystore file not found: " + ksf);
        }
    }
}

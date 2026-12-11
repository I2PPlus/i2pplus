package net.i2p.crypto;

import static net.i2p.crypto.SigUtil.intToASN1;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.ProviderException;
import java.security.PublicKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.X509EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeSet;
import javax.security.auth.x500.X500Principal;
import net.i2p.crypto.eddsa.EdDSAPublicKey;
import net.i2p.data.DataHelper;
import net.i2p.data.Signature;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.SimpleDataStructure;
import net.i2p.util.Addresses;
import net.i2p.util.ByteArrayStream;
import net.i2p.util.HexDump;
import net.i2p.util.RandomSource;

/**
 * <p>Generate keys and a selfsigned certificate, suitable for
 * storing in a Keystore with {@link net.i2p.crypto.KeyStoreUtil#storePrivateKey}.
 * All done programatically, no keytool, no BC libs, no sun classes.
 * Ref: RFC 2459, RFC 5280
 * <p>
 * This is coded to create a cert that is similar to what comes out of keytool.
 * <p>
 * NOTE: Recommended use is via {@link net.i2p.crypto.KeyStoreUtil#createKeys} and related methods.
 * This API may not be stable.
 *
 * @since 0.9.25
 */
public final class SelfSignedGenerator {

    /**
     * <p>The key and certificate generators below are static, and the only state is a
     * thread-local date format, so an instance carries nothing.
     */
    public SelfSignedGenerator() {}

    /** <p>Developer switch for extra logging. */
    private static final boolean DEBUG = false;

    /** <p>Per-thread formatter for the certificate dates. */
    private static final ThreadLocal<SimpleDateFormat> _DATE_FMT = ThreadLocal.withInitial(() -> {
        SimpleDateFormat fmt = new SimpleDateFormat("yyMMddHHmmss", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("GMT"));
        return fmt;
    });

    /** <p>OID of the CPS URI policy qualifier. */
    private static final String OID_QT_CPSURI = "1.3.6.1.5.5.7.2.1";
    /** <p>OID of the user notice policy qualifier. */
    private static final String OID_QT_UNOTICE = "1.3.6.1.5.5.7.2.2";
    /** <p>OID of the common name attribute. */
    private static final String OID_CN = "2.5.4.3";
    /** <p>OID of the country attribute. */
    private static final String OID_C = "2.5.4.6";
    /** <p>OID of the locality attribute. */
    private static final String OID_L = "2.5.4.7";
    /** <p>OID of the state or province attribute. */
    private static final String OID_ST = "2.5.4.8";
    /** <p>OID of the organization attribute. */
    private static final String OID_O = "2.5.4.10";
    /** <p>OID of the organizational unit attribute. */
    private static final String OID_OU = "2.5.4.11";
    /** <p>OID of the subject key identifier. */
    private static final String OID_SKI = "2.5.29.14";
    /** <p>OID of the key usage extension. */
    private static final String OID_USAGE = "2.5.29.15";
    /** <p>OID of the subject alternative name. */
    private static final String OID_SAN = "2.5.29.17";
    /** <p>OID of the basic constraints extension. */
    private static final String OID_BASIC = "2.5.29.19";
    /** <p>OID of the CRL number extension. */
    private static final String OID_CRLNUM = "2.5.29.20";
    /** <p>OID of the certificate policy extension. */
    private static final String OID_POLICY = "2.5.29.32";
    /** <p>OID of the any certificate policy. */
    private static final String OID_POLICY_ANY = "2.5.29.32.0";
    /** <p>OID of the authority key identifier. */
    private static final String OID_AKI = "2.5.29.35";
    /** <p>OID of the extended key usage extension. */
    private static final String OID_EKU = "2.5.29.37";
    /** <p>OID of the TLS server authentication purpose. */
    private static final String OID_ID_KP_SERVERAUTH = "1.3.6.1.5.5.7.3.1";

    /** <p>The OID strings, by name. */
    private static final Map<String, String> OIDS;

    static {
        OIDS = new HashMap<>(16);
        // only OIDs in the distinguished name need to be in here
        OIDS.put(OID_CN, "CN");
        OIDS.put(OID_C, "C");
        OIDS.put(OID_L, "L");
        OIDS.put(OID_ST, "ST");
        OIDS.put(OID_O, "O");
        OIDS.put(OID_OU, "OU");
    }

    /**
     * <p>Create a self-signed certificate with a new keypair.
     *
     * @param cname the common name, non-null. Must be a hostname or email address. IP addresses will not be correctly encoded.
     * @param ou The OU (organizational unit) in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param o The O (organization)in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param l The L (city or locality) in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param st The ST (state or province) in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param c The C (country) in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param validDays how many days from now the certificate stays valid
     * @param type the signature algorithm the certificate is signed with
     *
     * @return length 4 array:
     *         rv[0] is a Java PublicKey
     *         rv[1] is a Java PrivateKey
     *         rv[2] is a Java X509Certificate
     *         rv[3] is a Java X509CRL
     *
     * @throws GeneralSecurityException if the keypair cannot be generated or
     *                                  the certificate cannot be signed
     */
    public static Object[] generate(
            String cname, String ou, String o, String l, String st, String c, int validDays, SigType type)
            throws GeneralSecurityException {
        return generate(cname, null, ou, o, l, st, c, validDays, type);
    }

    /**
     * <p>Create a self-signed certificate with a new keypair.
     *
     * @param cname the common name, non-null. Must be a hostname or email address. IP addresses will not be correctly encoded.
     * @param altNames the Subject Alternative Names. May be null. May contain hostnames and/or IP addresses.
     *                 cname, localhost, 127.0.0.1, and ::1 will be automatically added.
     *
     * @param ou The OU (organizational unit) in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param o The O (organization)in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param l The L (city or locality) in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param st The ST (state or province) in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param c The C (country) in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param validDays how long the certificate stays valid
     * @param type the signature type to generate the keypair for
     *
     * @return length 4 array:
     *         rv[0] is a Java PublicKey
     *         rv[1] is a Java PrivateKey
     *         rv[2] is a Java X509Certificate
     *         rv[3] is a Java X509CRL
     *
     * @throws GeneralSecurityException if the keypair cannot be generated or signed
     * @since 0.9.34 added altNames param
     */
    public static Object[] generate(
            String cname,
            Set<String> altNames,
            String ou,
            String o,
            String l,
            String st,
            String c,
            int validDays,
            SigType type)
            throws GeneralSecurityException {
        SimpleDataStructure[] keys = KeyGenerator.getInstance().generateSigningKeys(type);
        SigningPublicKey pub = (SigningPublicKey) keys[0];
        SigningPrivateKey priv = (SigningPrivateKey) keys[1];
        PublicKey jpub = SigUtil.toJavaKey(pub);
        PrivateKey jpriv = SigUtil.toJavaKey(priv);
        try {
            return generate(jpub, jpriv, priv, type, cname, altNames, ou, o, l, st, c, validDays);
        } catch (ProviderException pe) {
            // PE is unchecked
            throw new GeneralSecurityException(pe);
        }
    }

    /**
     * <p>Create a self-signed certificate for the existing private key.
     *
     * @param priv the key to sign the new certificate with
     * @param cname the common name, non-null. Must be a hostname or email address. IP addresses will not be correctly encoded.
     * @param validDays how long the certificate stays valid
     * @return the X509Certificate signed by priv, valid for validDays from now
     * @throws GeneralSecurityException if the certificate cannot be built or signed
     * @since 0.9.46
     */
    public static X509Certificate generate(SigningPrivateKey priv, String cname, int validDays)
            throws GeneralSecurityException {
        SigningPublicKey pub = priv.toPublic();
        PublicKey jpub = SigUtil.toJavaKey(pub);
        PrivateKey jpriv = SigUtil.toJavaKey(priv);
        SigType type = priv.getType();
        Object[] o = generate(jpub, jpriv, priv, type, cname, null, null, null, null, null, null, validDays);
        return (X509Certificate) o[2];
    }

    /**
     * <p>Create a self-signed certificate with the given keypair.
     *
     * @param jpub the public key to be embedded in the certificate, as a Java key
     * @param jpriv the private key as a Java key, currently unused
     * @param priv the signing private key used to sign the certificate
     * @param type the signature type, must be a supported type, non-null
     * @param cname the common name, non-null. Must be a hostname or email address. IP addresses will not be correctly encoded.
     * @param altNames the Subject Alternative Names. May be null. May contain hostnames and/or IP addresses.
     *                 cname, localhost, 127.0.0.1, and ::1 will be automatically added.
     *
     * @param ou The OU (organizational unit) in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param o The O (organization) in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param l The L (city or locality) in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param st The ST (state or province) in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param c The C (country) in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param validDays the certificate validity period, in days from now
     *
     * @return length 4 array:
     *         rv[0] is a Java PublicKey
     *         rv[1] is a Java PrivateKey
     *         rv[2] is a Java X509Certificate
     *         rv[3] is a Java X509CRL
     *
     * @throws java.security.GeneralSecurityException if the signature type is not supported,
     *                                                or signing the certificate fails
     * @since 0.9.34 added altNames param
     */
    private static Object[] generate(
            PublicKey jpub,
            PrivateKey jpriv,
            SigningPrivateKey priv,
            SigType type,
            String cname,
            Set<String> altNames,
            String ou,
            String o,
            String l,
            String st,
            String c,
            int validDays)
            throws GeneralSecurityException {
        String oid;
        switch (type) {
            case DSA_SHA1:
            case ECDSA_SHA256_P256:
            case ECDSA_SHA384_P384:
            case ECDSA_SHA512_P521:
            case RSA_SHA256_2048:
            case RSA_SHA384_3072:
            case RSA_SHA512_4096:
            case EdDSA_SHA512_Ed25519:
            case EdDSA_SHA512_Ed25519ph:
                oid = type.getOID();
                break;
            default:
                throw new GeneralSecurityException("Unsupported: " + type);
        }
        byte[] sigoid = getEncodedOIDSeq(oid);

        // ProviderException thrown here
        byte[] tbs = genTBS(cname, altNames, ou, o, l, st, c, validDays, sigoid, jpub);
        int tbslen = tbs.length;

        Signature sig = DSAEngine.getInstance().sign(tbs, priv);
        if (sig == null) throw new GeneralSecurityException("sig failed");
        byte[] sigbytes = SigUtil.toJavaSig(sig);

        int seqlen = tbslen + sigoid.length + spaceFor(sigbytes.length + 1);
        int totlen = spaceFor(seqlen);
        byte[] cb = new byte[totlen];
        int idx = 0;

        // construct the whole encoded cert
        cb[idx++] = 0x30;
        idx = intToASN1(cb, idx, seqlen);

        // TBS cert
        System.arraycopy(tbs, 0, cb, idx, tbs.length);
        idx += tbs.length;

        // sig algo
        System.arraycopy(sigoid, 0, cb, idx, sigoid.length);
        idx += sigoid.length;

        // sig (bit string)
        cb[idx++] = 0x03;
        idx = intToASN1(cb, idx, sigbytes.length + 1);
        cb[idx++] = 0;
        System.arraycopy(sigbytes, 0, cb, idx, sigbytes.length);

        if (DEBUG) {
            System.out.println("Sig OID");
            System.out.println(HexDump.dump(sigoid));
            System.out.println("Signature");
            System.out.println(HexDump.dump(sigbytes));
            System.out.println("Whole cert");
            System.out.println(HexDump.dump(cb));
        }
        ByteArrayInputStream bais = new ByteArrayInputStream(cb);

        X509Certificate cert;
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            cert = (X509Certificate) cf.generateCertificate(bais);
            cert.checkValidity();
        } catch (IllegalArgumentException iae) {
            throw new GeneralSecurityException("cert error", iae);
        }
        X509CRL crl = generateCRL(cert, validDays, 1, sigoid, priv);

        // some simple tests
        PublicKey cpub = cert.getPublicKey();
        cert.verify(cpub);
        if (!cpub.equals(jpub)) {
            boolean ok = false;
            if ((jpub instanceof EdDSAPublicKey) && cpub.getClass().getName().equals("sun.security.x509.X509Key")) {
                // X509Certificate will sometimes contain an X509Key rather than the EdDSAPublicKey itself; the
                // contained
                // key is valid but needs to be instanced as an EdDSAPublicKey before it can be used.
                try {
                    cpub = new EdDSAPublicKey(new X509EncodedKeySpec(cpub.getEncoded()));
                    ok = cpub.equals(jpub);
                } catch (InvalidKeySpecException ex) { /* ignored */ }
            }
            if (!ok)
                throw new GeneralSecurityException(
                        "pubkey mismatch, in: " + jpub.getClass() + " cert: " + cpub.getClass());
        }
        // todo crl tests

        Object[] rv = {jpub, jpriv, cert, crl};
        return rv;
    }

    /**
     * <p>Create a renewed certificate from the given cert and keypair.
     *
     * @param cert the old cert to be replaced
     * @param jpriv the private key
     *
     * @param validDays how long the renewed certificate stays valid
     * @return length 4 array:
     *         rv[0] is a Java PublicKey, from cert as passed in
     *         rv[1] is a Java PrivateKey, jpriv as passed in
     *         rv[2] is a Java X509Certificate, new one
     *         rv[3] is a Java X509CRL, new one
     *
     * @throws GeneralSecurityException if the renewed certificate cannot be signed
     * @since 0.9.34 added altNames param
     */
    public static Object[] renew(X509Certificate cert, PrivateKey jpriv, int validDays)
            throws GeneralSecurityException {
        String cname = CertUtil.getSubjectValue(cert, "CN");
        if (cname == null) cname = "localhost";
        String ou = CertUtil.getSubjectValue(cert, "OU");
        String o = CertUtil.getSubjectValue(cert, "O");
        String l = CertUtil.getSubjectValue(cert, "L");
        String st = CertUtil.getSubjectValue(cert, "ST");
        String c = CertUtil.getSubjectValue(cert, "C");
        Set<String> altNames = CertUtil.getSubjectAlternativeNames(cert);
        SigningPrivateKey priv = SigUtil.fromJavaKey(jpriv);
        SigType type = priv.getType();
        SigningPublicKey pub = KeyGenerator.getSigningPublicKey(priv);
        PublicKey jpub = SigUtil.toJavaKey(pub);
        if (type == null) throw new GeneralSecurityException("Unsupported: " + jpriv);
        return generate(jpub, jpriv, priv, type, cname, altNames, ou, o, l, st, c, validDays);
    }

    /**
     * <p>Generate a CRL for the given cert, signed with the given private key.
     *
     * @param cert the certificate whose issuer signs the CRL and which is listed as revoked
     * @param validDays the CRL validity period, in days from now
     * @param crlNum the CRL number extension value, 0-255
     * @param sigoid the encoded signature algorithm OID sequence, as from getEncodedOIDSeq()
     * @param priv the signing private key used to sign the CRL
     * @return the CRL object parsed back from the encoded bytes
     * @throws java.security.GeneralSecurityException if signing fails or the CRL cannot be parsed
     */
    private static X509CRL generateCRL(
            X509Certificate cert, int validDays, int crlNum, byte[] sigoid, SigningPrivateKey priv)
            throws GeneralSecurityException {
        byte[] tbs = genTBSCRL(cert, validDays, crlNum, sigoid);
        int tbslen = tbs.length;

        Signature sig = DSAEngine.getInstance().sign(tbs, priv);
        if (sig == null) throw new GeneralSecurityException("sig failed");
        byte[] sigbytes = SigUtil.toJavaSig(sig);

        int seqlen = tbslen + sigoid.length + spaceFor(sigbytes.length + 1);
        int totlen = spaceFor(seqlen);
        byte[] cb = new byte[totlen];
        int idx = 0;

        // construct the whole encoded cert
        cb[idx++] = 0x30;
        idx = intToASN1(cb, idx, seqlen);

        // TBS cert
        System.arraycopy(tbs, 0, cb, idx, tbs.length);
        idx += tbs.length;

        // sig algo
        System.arraycopy(sigoid, 0, cb, idx, sigoid.length);
        idx += sigoid.length;

        // sig (bit string)
        cb[idx++] = 0x03;
        idx = intToASN1(cb, idx, sigbytes.length + 1);
        cb[idx++] = 0;
        System.arraycopy(sigbytes, 0, cb, idx, sigbytes.length);
        ByteArrayInputStream bais = new ByteArrayInputStream(cb);

        X509CRL rv;
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            // wow, unlike for x509Certificates, there's no validation here at all
            // ASN.1 errors don't cause any exceptions
            rv = (X509CRL) cf.generateCRL(bais);
        } catch (IllegalArgumentException iae) {
            throw new GeneralSecurityException("cert error", iae);
        }

        return rv;
    }

    /**
     * <p>Generate the TBS portion of the certificate.
     *
     * @param cname the common name, non-null
     * @param altNames the Subject Alternative Names. May be null. May contain hostnames and/or IP addresses.
     *                 cname, localhost, 127.0.0.1, and ::1 will be automatically added.
     *
     * @param ou The OU (organizational unit) in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param o The O (organization) in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param l The L (city or locality) in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param st The ST (state or province) in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param c The C (country) in the distinguished name, non-null before 0.9.28, may be null as of 0.9.28
     * @param validDays the certificate validity period, in days from now
     * @param sigoid the encoded signature algorithm OID sequence, as from getEncodedOIDSeq()
     * @param jpub the public key to be embedded in the certificate, as a Java key
     * @return the encoded to-be-signed certificate, including the algorithm identifier but
     *         not the signature
     */
    private static byte[] genTBS(
            String cname,
            Set<String> altNames,
            String ou,
            String o,
            String l,
            String st,
            String c,
            int validDays,
            byte[] sigoid,
            PublicKey jpub)
 {
        // a0 ???, int = 2
        byte[] version = {(byte) 0xa0, 3, 2, 1, 2};

        // positive serial number (long)
        byte[] serial = new byte[11];
        serial[0] = 2;
        serial[1] = 9;
        RandomSource.getInstance().nextBytes(serial, 2, 9);
        serial[2] &= 0x7f;

        // going to use this for both issuer and subject
        StringBuilder buf = new StringBuilder(128); // NOPMD - AvoidUnnecessaryStringBuilderCreation
        buf.append("CN=").append(cname);
        if (ou != null) buf.append(",OU=").append(ou);
        if (o != null) buf.append(",O=").append(o);
        if (l != null) buf.append(",L=").append(l);
        if (st != null) buf.append(",ST=").append(st);
        if (c != null) buf.append(",C=").append(c);
        String dname = buf.toString();
        byte[] issuer = (new X500Principal(dname, OIDS)).getEncoded();
        byte[] validity = getValidity(validDays);
        byte[] subject = issuer;

        // ProviderException thrown here
        byte[] pubbytes = jpub.getEncoded();
        byte[] extbytes = getExtensions(pubbytes, cname, altNames);

        int len = version.length
                + serial.length
                + sigoid.length
                + issuer.length
                + validity.length
                + subject.length
                + pubbytes.length
                + extbytes.length;

        int totlen = spaceFor(len);
        byte[] rv = new byte[totlen];
        int idx = 0;
        rv[idx++] = 0x30;
        idx = intToASN1(rv, idx, len);
        System.arraycopy(version, 0, rv, idx, version.length);
        idx += version.length;
        System.arraycopy(serial, 0, rv, idx, serial.length);
        idx += serial.length;
        System.arraycopy(sigoid, 0, rv, idx, sigoid.length);
        idx += sigoid.length;
        System.arraycopy(issuer, 0, rv, idx, issuer.length);
        idx += issuer.length;
        System.arraycopy(validity, 0, rv, idx, validity.length);
        idx += validity.length;
        System.arraycopy(subject, 0, rv, idx, subject.length);
        idx += subject.length;
        System.arraycopy(pubbytes, 0, rv, idx, pubbytes.length);
        idx += pubbytes.length;
        System.arraycopy(extbytes, 0, rv, idx, extbytes.length);

        if (DEBUG) {
            System.out.println(HexDump.dump(version));
            System.out.println("serial");
            System.out.println(HexDump.dump(serial));
            System.out.println("oid");
            System.out.println(HexDump.dump(sigoid));
            System.out.println("issuer");
            System.out.println(HexDump.dump(issuer));
            System.out.println("valid");
            System.out.println(HexDump.dump(validity));
            System.out.println("subject");
            System.out.println(HexDump.dump(subject));
            System.out.println("pub");
            System.out.println(HexDump.dump(pubbytes));
            System.out.println("extensions");
            System.out.println(HexDump.dump(extbytes));
            System.out.println("TBS cert");
            System.out.println(HexDump.dump(rv));
        }
        return rv;
    }

    /**
     * <p>Generate the TBS portion of the CRL.
     *
     * @param cert the certificate whose issuer is the CRL issuer and whose serial number is revoked
     * @param validDays the CRL validity period, in days from now
     * @param crlNum 0-255 because lazy
     * @param sigalg the encoded signature algorithm OID sequence
     * @return ASN.1 encoded object
     */
    private static byte[] genTBSCRL(X509Certificate cert, int validDays, int crlNum, byte[] sigalg)
 {
        // a0 ???, int = 2
        byte[] version = {2, 1, 1};
        byte[] issuer = cert.getIssuerX500Principal().getEncoded();

        byte[] serial = cert.getSerialNumber().toByteArray();
        if (serial.length > 255) throw new IllegalArgumentException();
        // backdate to allow for clock skew
        long now = System.currentTimeMillis() - (24L * 60 * 60 * 1000);
        long then = now + ((validDays + 1) * 24L * 60 * 60 * 1000);
        // used for CRL time and revocation time
        byte[] nowbytes = getDate(now);
        // used for next CRL time
        byte[] thenbytes = getDate(then);

        byte[] extbytes = getCRLExtensions(crlNum);

        int revlen = 2 + serial.length + nowbytes.length;
        int revseqlen = spaceFor(revlen);
        int revsseqlen = spaceFor(revseqlen);

        int len = version.length
                + sigalg.length
                + issuer.length
                + nowbytes.length
                + thenbytes.length
                + revsseqlen
                + extbytes.length;

        int totlen = spaceFor(len);
        byte[] rv = new byte[totlen];
        int idx = 0;
        rv[idx++] = 0x30;
        idx = intToASN1(rv, idx, len);
        System.arraycopy(version, 0, rv, idx, version.length);
        idx += version.length;
        System.arraycopy(sigalg, 0, rv, idx, sigalg.length);
        idx += sigalg.length;
        System.arraycopy(issuer, 0, rv, idx, issuer.length);
        idx += issuer.length;
        System.arraycopy(nowbytes, 0, rv, idx, nowbytes.length);
        idx += nowbytes.length;
        System.arraycopy(thenbytes, 0, rv, idx, thenbytes.length);
        idx += thenbytes.length;
        // the certs
        rv[idx++] = 0x30;
        idx = intToASN1(rv, idx, revseqlen);
        // the cert
        rv[idx++] = 0x30;
        idx = intToASN1(rv, idx, revlen);
        rv[idx++] = 0x02;
        rv[idx++] = (byte) serial.length;
        System.arraycopy(serial, 0, rv, idx, serial.length);
        idx += serial.length;
        System.arraycopy(nowbytes, 0, rv, idx, nowbytes.length);
        idx += nowbytes.length;
        // extensions
        System.arraycopy(extbytes, 0, rv, idx, extbytes.length);

        if (DEBUG) {
            System.out.println("version");
            System.out.println(HexDump.dump(version));
            System.out.println("sigalg");
            System.out.println(HexDump.dump(sigalg));
            System.out.println("issuer");
            System.out.println(HexDump.dump(issuer));
            System.out.println("now");
            System.out.println(HexDump.dump(nowbytes));
            System.out.println("then");
            System.out.println(HexDump.dump(thenbytes));
            System.out.println("serial");
            System.out.println(HexDump.dump(serial));
            System.out.println("extensions");
            System.out.println(HexDump.dump(extbytes));
            System.out.println("TBS CRL");
            System.out.println(HexDump.dump(rv));
        }
        return rv;
    }

    /**
     * <p>Total bytes needed to hold a value of the given length in ASN.1.
     *
     * @param val the length of the value, 65535 max
     * @return the length of the TLV
     */
    private static int spaceFor(int val) {
        int rv;
        if (val > 255) rv = 3;
        else if (val > 127) rv = 2;
        else rv = 1;
        return 1 + rv + val;
    }

    /**
     * <p>Sequence of two UTCDates.
     *
     * @param validDays the not-valid-after date is this many days past the backdated
     *                  not-valid-before date
     * @return 32 bytes ASN.1 encoded object
     */
    private static byte[] getValidity(int validDays) {
        byte[] rv = new byte[32];
        rv[0] = 0x30;
        rv[1] = 30;
        // backdate to allow for clock skew
        long now = System.currentTimeMillis() - (24L * 60 * 60 * 1000);
        long then = now + ((validDays + 1) * 24L * 60 * 60 * 1000);
        byte[] nowbytes = getDate(now);
        byte[] thenbytes = getDate(then);
        System.arraycopy(nowbytes, 0, rv, 2, 15);
        System.arraycopy(thenbytes, 0, rv, 17, 15);
        return rv;
    }

    /**
     * <p>A single UTCDate.
     *
     * @param now the instant to encode, in milliseconds since the epoch
     * @return 15 bytes ASN.1 encoded object
     */
    private static byte[] getDate(long now) {
        // UTCDate format (HH 0-23)
        byte[] nowbytes = DataHelper.getASCII(_DATE_FMT.get().format(Date.from(Instant.ofEpochMilli(now))));
        if (nowbytes.length != 12) throw new IllegalArgumentException();
        byte[] rv = new byte[15];
        rv[0] = 0x17;
        rv[1] = 13;
        System.arraycopy(nowbytes, 0, rv, 2, 12);
        rv[14] = (byte) 'Z';
        return rv;
    }

    /**
     * <p>Index into a DER-encoded SubjectPublicKeyInfo where the SKI/AKI hash input
     * begins, i.e. just past the outer SEQUENCE's tag and length.
     * <p>
     * A DER length is short-form when the first length octet has bit 8 clear, and
     * long-form otherwise, in which case that octet's low 7 bits are the number of
     * <em>following</em> length octets - 1 or 2 in practice. Reading the flag bit
     * instead of the count advanced the index by 128, so every DSA and RSA
     * certificate hashed a window starting 127 bytes into the key instead of just
     * past its header. Ed25519's 44-byte SPKI is short-form and was unaffected.
     *
     * @param der the DER-encoded SubjectPublicKeyInfo, at least 2 bytes long
     * @return the offset the identifier is hashed from
     * @since 0.9.72+
     */
    static int skiOffset(byte[] der) {
        int pidx = 1;
        int skip = der[pidx++];
        if ((skip & 0x80) != 0)
            pidx += skip & 0x7f;
        pidx++; // one further header octet
        return pidx;
    }

    /**
     * <p>Add the following extensions:
     * 1) Subject Key Identifier
     * 2) Key Usage
     * 3) Basic Constraints
     * 4) Subject Alternative Name
     * As of 0.9.34, adds 127.0.0.1 and ::1 to the SAN also
     * 5) Authority Key Identifier
     * (not necessarily output in that order)
     * <p>
     * Ref: RFC 5280.
     *
     * @param pubbytes the DER-encoded public key bit string the extension identifier is derived from
     * @param cname the common name, added to the SANs and used to decide if the cert is a CA
     * @param altNames the Subject Alternative Names. May be null. May contain hostnames and/or IP addresses.
     * cname, localhost, 127.0.0.1, and ::1 will be automatically added.
     *
     * @return ASN.1 encoded object
     */
    private static byte[] getExtensions(byte[] pubbytes, String cname, Set<String> altNames) {
        // RFC 2549 sec. 4.2.1.2
        // subject public key identifier is the sha1 hash of the bit string of the public key
        // without the tag, length, and igore fields
        int pidx = skiOffset(pubbytes);
        MessageDigest md = SHA1.getInstance();
        md.update(pubbytes, pidx, pubbytes.length - pidx);
        byte[] sha = md.digest();
        byte[] oid1 = getEncodedOID(OID_SKI);
        byte[] oid2 = getEncodedOID(OID_USAGE);
        byte[] oid3 = getEncodedOID(OID_BASIC);
        byte[] oid4 = getEncodedOID(OID_SAN);
        byte[] oid5 = getEncodedOID(OID_AKI);
        byte[] oid6 = getEncodedOID(OID_POLICY);
        byte[] oid7 = getEncodedOID(OID_POLICY_ANY);
        byte[] oid8 = getEncodedOID(OID_QT_UNOTICE);
        byte[] oid9 = getEncodedOID(OID_QT_CPSURI);
        byte[] oid10 = getEncodedOID(OID_EKU);
        byte[] oid11 = getEncodedOID(OID_ID_KP_SERVERAUTH);
        byte[] trueBytes = new byte[] {1, 1, (byte) 0xff};

        // extXlen does NOT include the 0x30 and length

        int wrap1len = spaceFor(sha.length);
        int ext1len = oid1.length + spaceFor(wrap1len);

        int wrap2len = 4;
        int ext2len = oid2.length + trueBytes.length + spaceFor(wrap2len);

        int wrap3len = spaceFor(trueBytes.length + 3); // + path length constraint INTEGER
        int ext3len = oid3.length + trueBytes.length + spaceFor(wrap3len);

        int wrap41len = 0;
        // SEQUENCE doesn't have to be sorted, but let's do it for consistency,
        // so it's platform-independent and the same after renewal
        if (altNames == null) {
            altNames = new TreeSet<>();
        } else {
            altNames = new TreeSet<>(altNames);
            altNames.remove("0:0:0:0:0:0:0:1"); // We don't want dup of "::1"
        }
        altNames.add(cname);
        final boolean isCA = !cname.contains("@") && !cname.endsWith(".family.i2p.net");
        if (isCA) {
            altNames.add("localhost");
            altNames.add("127.0.0.1");
            altNames.add("::1");
            // RFC 9476
            if (cname.endsWith(".i2p")) altNames.add(cname + ".alt");
        }
        for (String n : altNames) {
            int len;
            if (Addresses.isIPv4Address(n)) len = 4;
            else if (Addresses.isIPv6Address(n)) len = 16;
            else len = n.length();
            wrap41len += spaceFor(len);
        }
        int wrap4len = spaceFor(wrap41len);
        int ext4len = oid4.length + spaceFor(wrap4len);

        int wrap51len = wrap1len;
        int wrap5len = spaceFor(wrap51len);
        int ext5len = oid5.length + spaceFor(wrap5len);

        byte[] policyTextBytes = DataHelper.getASCII(
                "This self-signed certificate is required for secure local access to I2P services.");
        byte[] policyURIBytes = DataHelper.getASCII("https://geti2p.net/");
        int wrap61len = spaceFor(policyTextBytes.length); // usernotice ia5string
        int wrap62len = oid8.length + spaceFor(wrap61len); // PQ 1 Info OID + usernotice seq.
        int wrap63len = spaceFor(policyURIBytes.length); // uri ia5string
        int wrap64len = oid9.length + wrap63len; // PQ 2 Info OID + ia5string
        int wrap65len = spaceFor(wrap62len) + spaceFor(wrap64len); // qualifiers seq
        int wrap66len = spaceFor(oid7.length + wrap65len); // PInfo elements seq
        int wrap67len = spaceFor(wrap66len); // PInfo seq
        int wrap68len = spaceFor(wrap67len); // Policies seq
        int ext6len = oid6.length + spaceFor(wrap68len); // OID + octet string

        int wrap7len = spaceFor(oid11.length); // EKU OID
        int ext7len = oid10.length + spaceFor(wrap7len); // EKU

        int extslen = spaceFor(ext1len) + spaceFor(ext2len) + spaceFor(ext4len) + spaceFor(ext5len);
        if (isCA) extslen += spaceFor(ext3len) + spaceFor(ext6len) + spaceFor(ext7len);
        int seqlen = spaceFor(extslen);
        int totlen = spaceFor(seqlen);
        byte[] rv = new byte[totlen];
        int idx = 0;

        rv[idx++] = (byte) 0xa3;
        idx = intToASN1(rv, idx, seqlen);
        rv[idx++] = (byte) 0x30;
        idx = intToASN1(rv, idx, extslen);

        // Subject Key Identifier
        rv[idx++] = (byte) 0x30;
        idx = intToASN1(rv, idx, ext1len);
        System.arraycopy(oid1, 0, rv, idx, oid1.length);
        idx += oid1.length;
        // octet string wraps an octet string
        rv[idx++] = (byte) 0x04;
        idx = intToASN1(rv, idx, wrap1len);
        rv[idx++] = (byte) 0x04;
        idx = intToASN1(rv, idx, sha.length);
        System.arraycopy(sha, 0, rv, idx, sha.length);
        idx += sha.length;

        // Authority Key Identifier
        rv[idx++] = (byte) 0x30;
        idx = intToASN1(rv, idx, ext5len);
        System.arraycopy(oid5, 0, rv, idx, oid5.length);
        idx += oid5.length;
        // octet string wraps a sequence containing a choice 0 (key identifier) byte string
        rv[idx++] = (byte) 0x04;
        idx = intToASN1(rv, idx, wrap5len);
        rv[idx++] = (byte) 0x30;
        idx = intToASN1(rv, idx, wrap51len);
        rv[idx++] = (byte) 0x80; // choice
        idx = intToASN1(rv, idx, sha.length);
        System.arraycopy(sha, 0, rv, idx, sha.length);
        idx += sha.length;

        if (isCA) {
            // Basic Constraints (critical)
            rv[idx++] = (byte) 0x30;
            idx = intToASN1(rv, idx, ext3len);
            System.arraycopy(oid3, 0, rv, idx, oid3.length);
            idx += oid3.length;
            System.arraycopy(trueBytes, 0, rv, idx, trueBytes.length);
            idx += trueBytes.length;
            // octet string wraps an sequence containing TRUE and path length constraint INTEGER
            rv[idx++] = (byte) 0x04;
            idx = intToASN1(rv, idx, wrap3len);
            rv[idx++] = (byte) 0x30;
            idx = intToASN1(rv, idx, trueBytes.length + 3);
            System.arraycopy(trueBytes, 0, rv, idx, trueBytes.length);
            idx += trueBytes.length;
            // INTEGER path length = 0
            rv[idx++] = 0x02;
            rv[idx++] = 1;
            rv[idx++] = 0;
        }

        // Key Usage (critical)
        rv[idx++] = (byte) 0x30;
        idx = intToASN1(rv, idx, ext2len);
        System.arraycopy(oid2, 0, rv, idx, oid2.length);
        idx += oid2.length;
        System.arraycopy(trueBytes, 0, rv, idx, trueBytes.length);
        idx += trueBytes.length;
        // octet string wraps a bit string
        rv[idx++] = (byte) 0x04;
        idx = intToASN1(rv, idx, wrap2len);
        rv[idx++] = (byte) 0x03;
        rv[idx++] = (byte) 0x02;
        rv[idx++] = (byte) 0x01;
        rv[idx++] = (byte) 0xa6; // sig, key encipherment, cert, CRL

        // Subject Alternative Name
        rv[idx++] = (byte) 0x30;
        idx = intToASN1(rv, idx, ext4len);
        System.arraycopy(oid4, 0, rv, idx, oid4.length);
        idx += oid4.length;
        // octet string wraps a sequence containing the names and IP addresses
        rv[idx++] = (byte) 0x04;
        idx = intToASN1(rv, idx, wrap4len);
        rv[idx++] = (byte) 0x30;
        idx = intToASN1(rv, idx, wrap41len);
        for (String n : altNames) {
            byte[] b;
            if (Addresses.isIPv4Address(n) || Addresses.isIPv6Address(n)) {
                b = Addresses.getIP(n);
                if (b == null) throw new IllegalArgumentException("fail " + n); // shouldn't happen
                rv[idx++] = (byte) 0x87; // choice, octet string for IP address
            } else {
                b = DataHelper.getASCII(n);
                rv[idx++] = (byte) (isCA ? 0x82 : 0x81); // choice, dNSName or rfc822Name, IA5String implied
            }
            idx = intToASN1(rv, idx, b.length);
            System.arraycopy(b, 0, rv, idx, b.length);
            idx += b.length;
        }

        // Policy
        // https://www.sysadmins.lv/blog-en/certificate-policies-extension-all-you-should-know-part-1.aspx
        if (isCA) {
            rv[idx++] = (byte) 0x30;
            idx = intToASN1(rv, idx, ext6len);
            System.arraycopy(oid6, 0, rv, idx, oid6.length);
            idx += oid6.length;
            rv[idx++] = (byte) 0x04; // octet string wraps a sequence
            idx = intToASN1(rv, idx, wrap68len);
            rv[idx++] = (byte) 0x30; // Policies seq
            idx = intToASN1(rv, idx, wrap67len);
            rv[idx++] = (byte) 0x30; // Policy info seq
            idx = intToASN1(rv, idx, wrap66len);
            System.arraycopy(oid7, 0, rv, idx, oid7.length);
            idx += oid7.length;
            rv[idx++] = (byte) 0x30; // Policy qualifiers seq
            idx = intToASN1(rv, idx, wrap65len);

            // This should be what IE links to as "Issuer Statement"
            rv[idx++] = (byte) 0x30; // Policy qualifier info 2 seq
            idx = intToASN1(rv, idx, wrap64len);
            System.arraycopy(oid9, 0, rv, idx, oid9.length);
            idx += oid9.length;
            rv[idx++] = (byte) 0x16; // choice 0 URI ia5string
            idx = intToASN1(rv, idx, policyURIBytes.length);
            System.arraycopy(policyURIBytes, 0, rv, idx, policyURIBytes.length);
            idx += policyURIBytes.length;

            // User notice text
            rv[idx++] = (byte) 0x30; // Policy qualifier info 1 seq
            idx = intToASN1(rv, idx, wrap62len);
            System.arraycopy(oid8, 0, rv, idx, oid8.length);
            idx += oid8.length;
            rv[idx++] = (byte) 0x30; // choice 1 notice seq.
            idx = intToASN1(rv, idx, wrap61len);
            rv[idx++] = (byte) 0x16; // choice 0 ia5string
            idx = intToASN1(rv, idx, policyTextBytes.length);
            System.arraycopy(policyTextBytes, 0, rv, idx, policyTextBytes.length);
            idx += policyTextBytes.length;
        }

        // EKU
        if (isCA) {
            rv[idx++] = (byte) 0x30;
            idx = intToASN1(rv, idx, ext7len);
            System.arraycopy(oid10, 0, rv, idx, oid10.length);
            idx += oid10.length;
            rv[idx++] = (byte) 0x04; // octet string wraps a sequence
            idx = intToASN1(rv, idx, wrap7len);
            rv[idx++] = (byte) 0x30; // seq.
            idx = intToASN1(rv, idx, oid11.length);
            System.arraycopy(oid11, 0, rv, idx, oid11.length);
        }

        return rv;
    }

    /**
     * <p>Generate the extensions section of the CRL.
     *
     * @param crlNum 0-255 because lazy
     * @return 16 bytes ASN.1 encoded object
     */
    private static byte[] getCRLExtensions(int crlNum) {
        if (crlNum < 0 || crlNum > 255) throw new IllegalArgumentException();
        byte[] oid = getEncodedOID(OID_CRLNUM);
        int extlen = oid.length + 5;
        int extslen = spaceFor(extlen);
        int seqlen = spaceFor(extslen);
        int totlen = spaceFor(seqlen);
        byte[] rv = new byte[totlen];
        int idx = 0;
        rv[idx++] = (byte) 0xa0;
        idx = intToASN1(rv, idx, seqlen);
        rv[idx++] = (byte) 0x30;
        idx = intToASN1(rv, idx, extslen);
        rv[idx++] = (byte) 0x30;
        idx = intToASN1(rv, idx, extlen);
        System.arraycopy(oid, 0, rv, idx, oid.length);
        idx += oid.length;
        // don't know why we wrap the int in an octet string
        rv[idx++] = (byte) 0x04;
        rv[idx++] = (byte) 3;
        rv[idx++] = (byte) 0x02;
        rv[idx++] = (byte) 1;
        rv[idx] = (byte) crlNum;
        return rv;
    }

    /**
     * <p>0x30 len 0x06 len encodedbytes... 0x05 0.
     *
     * @param oid the dotted object identifier, e.g. 1.2.840.113549.1.1.1
     * @return ASN.1 encoded object
     * @throws IllegalArgumentException if getEncodedOID() rejects the identifier as invalid
     */
    private static byte[] getEncodedOIDSeq(String oid) {
        byte[] b = getEncodedOID(oid);
        ByteArrayStream baos = new ByteArrayStream(4 + b.length);
        baos.write(0x30);
        // len to be filled in later
        baos.write(0);
        baos.write(b, 0, b.length);
        // NULL
        baos.write(0x05);
        baos.write(0);
        byte[] rv = baos.toByteArray();
        rv[1] = (byte) (rv.length - 2);
        return rv;
    }

    /**
     * <p>0x06 len encodedbytes...
     *
     * @param oid the dotted object identifier, e.g. 1.2.840.113549.1.1.1
     * @return ASN.1 encoded object
     * @throws IllegalArgumentException if the identifier has fewer than two components, a component is
     *                                  out of range, or the encoding exceeds 127 bytes
     */
    private static byte[] getEncodedOID(String oid) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        baos.write(0x06);
        // len to be filled in later
        baos.write(0);
        String[] f = DataHelper.split(oid, "[.]");
        if (f.length < 2) throw new IllegalArgumentException("length: " + f.length);
        baos.write((40 * Integer.parseInt(f[0])) + Integer.parseInt(f[1]));
        for (int i = 2; i < f.length; i++) {
            int v = Integer.parseInt(f[i]);
            if (v >= 128 * 128 * 128 || v < 0) throw new IllegalArgumentException();
            if (v >= 128 * 128) baos.write((v >> 14) | 0x80);
            if (v >= 128) baos.write((v >> 7) | 0x80);
            baos.write(v & 0x7f);
        }
        byte[] rv = baos.toByteArray();
        if (rv.length > 129) throw new IllegalArgumentException();
        rv[1] = (byte) (rv.length - 2);
        return rv;
    }

    /**
     * <p>
     * Note: For CLI testing, use java -jar {@code i2p.jar} su3file keygen pubkey.crt keystore.ks commonName.
     *
     * @param args the command line, starting with the subcommand
     * @throws Exception if the subcommand fails
     */
    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            usage();
        } else if (args[0].equals("keygen")) {
            if (args.length >= 4) SU3File.main(args);
            else usage();
        } else if (args[0].equals("renew")) {
            if (args.length >= 3) {
                String ksPW;
                String cert;
                String ks;
                if (args[1].equals("-p")) {
                    ksPW = args[2];
                    cert = args[3];
                    ks = args[4];
                } else {
                    ksPW = KeyStoreUtil.DEFAULT_KEYSTORE_PASSWORD;
                    cert = args[1];
                    ks = args[2];
                }
                String keypw = "";
                try {
                    while (keypw.length() < 6) {
                        System.out.print("Enter password for key: ");
                        keypw = DataHelper.readLine(System.in);
                        if (keypw == null) {
                            System.out.println("\nEOF reading password");
                            System.exit(1);
                        }
                        keypw = keypw.trim();
                        if (!keypw.isEmpty() && keypw.length() < 6)
                            System.out.println("Key password must be at least 6 characters");
                    }
                } catch (IOException ioe) {
                    System.out.println("Error asking for password");
                    throw ioe;
                }
                File ksf = new File(ks);
                X509Certificate newCert = KeyStoreUtil.renewPrivateKeyCertificate(ksf, ksPW, null, keypw, 3652);
                CertUtil.saveCert(newCert, new File(cert));
                System.out.println("Certificate renewed for 10 years, and stored in " + cert + " and " + ks);
            } else {
                usage();
            }
        } else {
            usage();
        }
    }

    /** <p>Prints the command line usage text. */
    private static void usage() {
        System.err.println(
                "Usage: selfsignedgenerator keygen [-t type|code] [-p keystorepw] [-r crlFile.crl] publicKeyFile.crt"
                        + " keystore.ks localhost\n"
                        + "       selfsignedgenerator renew  [-p keystorepw] publicKeyFile.crt keystore.ks");
    }

}

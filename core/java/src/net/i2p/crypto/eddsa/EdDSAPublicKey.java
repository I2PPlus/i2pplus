package net.i2p.crypto.eddsa;

import net.i2p.crypto.eddsa.math.GroupElement;
import net.i2p.crypto.eddsa.spec.EdDSANamedCurveTable;
import net.i2p.crypto.eddsa.spec.EdDSAParameterSpec;
import net.i2p.crypto.eddsa.spec.EdDSAPublicKeySpec;

import java.security.PublicKey;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;

/**
 * <p>An EdDSA public key.
 * <p>
 * For compatibility with older releases, decoding supports both RFC 8410 and an
 * older draft specification.
 *
 * @see <a href="https://tools.ietf.org/html/rfc8410">RFC 8410</a>
 * @see <a href="https://tools.ietf.org/html/draft-josefsson-pkix-eddsa-04">Older draft
 *      specification</a>
 * @since 0.9.15
 */
public class EdDSAPublicKey implements EdDSAKey, PublicKey {
    /** <p>Pinned for serialized-form compatibility. */
    private static final long serialVersionUID = 9837459837498475L;
    /** <p>The public key point. */
    private final GroupElement A;
    /** <p>The negated public key point, lazily initialized. Volatile for safe publication across verify threads. */
    private volatile GroupElement Aneg = null;
    /** <p>The encoded public key (Abyte). */
    private final byte[] Abyte;
    /** <p>Ed dsa spec. */
    private final EdDSAParameterSpec edDsaSpec;

    /** <p>First object identifier in the 1.3.101.xxx range. */
    private static final int OID_OLD = 100;
    /** <p>Object identifier for Ed25519. */
    private static final int OID_ED25519 = 112;
    /** <p>Offset of the object identifier in the encoded key. */
    private static final int OID_BYTE = 8;
    /** <p>Offset of the identifier length in the encoded key. */
    private static final int IDLEN_BYTE = 3;

    /**
     * <p>Takes the public point A and its curve parameters from the spec.
     *
     * @param spec the public key specification
     */
    public EdDSAPublicKey(EdDSAPublicKeySpec spec) {
        this.A = spec.getA();
        this.Abyte = this.A.toByteArray();
        this.edDsaSpec = spec.getParams();
    }

    /**
     * <p>Create from X.509.
     *
     * @param spec the X.509 key specification
     * @throws InvalidKeySpecException if the spec is invalid
     */
    public EdDSAPublicKey(X509EncodedKeySpec spec) throws InvalidKeySpecException {
        this(new EdDSAPublicKeySpec(decode(spec.getEncoded()), EdDSANamedCurveTable.ED_25519_CURVE_SPEC));
    }

    /**
     * <p>The reported algorithm name for all EdDSA keys.
     *
     * @return the JCA algorithm name shared by all EdDSA keys, "EdDSA"
     */
    @Override
    public String getAlgorithm() {
        return KEY_ALGORITHM;
    }

    /**
     * <p>The encoding format of the key.
     *
     * @return the JCA key encoding format, always "X.509"
     */
    @Override
    public String getFormat() {
        return "X.509";
    }

    /**
     * <p>Returns the public key in its canonical encoding.
     * <p>
     * This implements the following specs:
     * <ul>
     * <li>General encoding: <a href="https://tools.ietf.org/html/rfc8410">RFC 8410</a></li>
     * <li>Key encoding: <a href="https://tools.ietf.org/html/rfc8032">RFC 8032</a></li>
     * </ul>
     * <p>
     * For keys in older formats, decoding and then re-encoding is sufficient to
     * migrate them to the canonical encoding.
     * <p>
     * Relevant spec quotes:
     * <pre>
     *      In the X.509 certificate, the subjectPublicKeyInfo field has the
     *      SubjectPublicKeyInfo type, which has the following ASN.1 syntax:
     *
     *      SubjectPublicKeyInfo  ::=  SEQUENCE  {
     *        algorithm         AlgorithmIdentifier,
     *        subjectPublicKey  BIT STRING
     *      }
     * </pre>
     * <pre>
     *      AlgorithmIdentifier  ::=  SEQUENCE  {
     *        algorithm   OBJECT IDENTIFIER,
     *        parameters  ANY DEFINED BY algorithm OPTIONAL
     *      }
     *
     *      For all of the OIDs, the parameters MUST be absent.
     * </pre>
     * <pre>
     *      id-Ed25519   OBJECT IDENTIFIER ::= { 1 3 101 112 }
     * </pre>
     *
     * @return 44 bytes for Ed25519, null for other curves
     */
    @Override
    public byte[] getEncoded() {
        if (!edDsaSpec.equals(EdDSANamedCurveTable.ED_25519_CURVE_SPEC)) return new byte[0];
        int totlen = 12 + Abyte.length;
        byte[] rv = new byte[totlen];
        int idx = 0;
        // sequence
        rv[idx++] = 0x30;
        rv[idx++] = (byte) (totlen - 2);
        // Algorithm Identifier
        // sequence
        rv[idx++] = 0x30;
        rv[idx++] = 5;
        // OID
        // https://msdn.microsoft.com/en-us/library/windows/desktop/bb540809%28v=vs.85%29.aspx
        rv[idx++] = 0x06;
        rv[idx++] = 3;
        rv[idx++] = (1 * 40) + 3;
        rv[idx++] = 101;
        rv[idx++] = (byte) OID_ED25519;
        // params - absent
        // the key
        rv[idx++] = 0x03; // bit string
        rv[idx++] = (byte) (1 + Abyte.length);
        rv[idx++] = 0; // number of trailing unused bits
        System.arraycopy(Abyte, 0, rv, idx, Abyte.length);
        return rv;
    }

    /**
     * <p>Extracts the public key bytes from the provided encoding.
     * <p>
     * This will decode data conforming to RFC 8410 or the older draft spec at
     * https://tools.ietf.org/html/draft-josefsson-pkix-eddsa-04.
     * <p>
     * Per RFC 8410 section 3, this function WILL accept a parameter value of
     * NULL, as it is required for interoperability with the default Java keystore.
     * Other implementations MUST NOT copy this behaviour from here unless they also
     * need to read keys from the default Java keystore.
     * <p>
     * This is really dumb for now. It does not use a general-purpose ASN.1 decoder.
     * See also {@link #getEncoded()}.
     *
     * @param d the encoded key bytes from the keystore
     * @return 32 bytes for Ed25519, throws for other curves
     * @throws InvalidKeySpecException if the encoding is not a supported EdDSA key spec
     * @since 0.9.25
     */
    private static byte[] decode(byte[] d) throws InvalidKeySpecException {
        try {
            //
            // Setup and OID check
            //
            int totlen = 44;
            int idlen = 5;
            int doid = d[OID_BYTE];
            if (doid == OID_OLD) {
                totlen = 47;
                idlen = 8;
            } else if (doid == OID_ED25519) {
                // Detect parameter value of NULL
                if (d[IDLEN_BYTE] == 7) {
                    totlen = 46;
                    idlen = 7;
                }
            } else {
                throw new InvalidKeySpecException("unsupported key spec");
            }

            //
            // Pre-decoding check
            //
            if (d.length != totlen) {
                throw new InvalidKeySpecException("invalid key spec length");
            }

            //
            // Decoding
            //
            int idx = 0;
            if (d[idx++] != 0x30 || d[idx++] != (totlen - 2) || d[idx++] != 0x30 || d[idx++] != idlen || d[idx++] != 0x06 || d[idx++] != 3 || d[idx++] != (1 * 40) + 3 || d[idx++] != 101) {
                throw new InvalidKeySpecException("unsupported key spec");
            }
            idx++; // OID, checked above
            // parameters only with old OID
            if (doid == OID_OLD && (d[idx++] != 0x0a || d[idx++] != 1 || d[idx++] != 1)) {
                throw new InvalidKeySpecException("unsupported key spec");
            } else {
                // Handle parameter value of NULL
                //
                // Quoting RFC 8410 section 3:
                // re-encoding to pass on), so we must accept it.
                if (idlen == 7 && (d[idx++] != 0x05 || d[idx++] != 0)) {
                    throw new InvalidKeySpecException("unsupported key spec");
                }
            }
            if (d[idx++] != 0x03 || d[idx++] != 33 || d[idx++] != 0) {
                throw new InvalidKeySpecException("unsupported key spec");
            }
            byte[] rv = new byte[32];
            System.arraycopy(d, idx, rv, 0, 32);
            return rv;
        } catch (IndexOutOfBoundsException ioobe) {
            throw new InvalidKeySpecException(ioobe);
        }
    }

    /**
     * <p>The EdDSA domain parameters for the key.
     *
     * @return the EdDSAParameterSpec naming the curve and hash algorithm
     */
    @Override
    public EdDSAParameterSpec getParams() {
        return edDsaSpec;
    }

    /**
     * <p>The public key point A.
     *
     * @return A as a group element on the curve
     */
    public GroupElement getA() {
        return A;
    }

    /**
     * <p>The negated public key point.
     *
     * @return -A, computed on first use and cached
     */
    public GroupElement getNegativeA() {
        // Only read Aneg once, otherwise read re-ordering might occur between
        // here and return. Requires all GroupElement's fields to be final.
        GroupElement ourAneg = Aneg;
        if (ourAneg == null) {
            ourAneg = A.negate();
            Aneg = ourAneg;
        }
        return ourAneg;
    }

    /**
     * <p>The encoded public key.
     *
     * @return The public key bytes.
     */
    public byte[] getAbyte() {
        return Abyte;
    }

    /**
     * <p>Hash code of the public key bytes, for use in hash tables.
     *
     * @return whether h code is present
     * @since 0.9.25
     */
    @Override
    public int hashCode() {
        return Arrays.hashCode(Abyte);
    }

    /**
     * <p>Whether this key is equal to the given key.
     *
     * @return true if equal
     * @since 0.9.25
     */
    @Override
    public boolean equals(Object o) {
        if (o == this) return true;
        if (!(o instanceof EdDSAPublicKey)) return false;
        EdDSAPublicKey pk = (EdDSAPublicKey) o;
        return Arrays.equals(Abyte, pk.getAbyte()) && edDsaSpec.equals(pk.getParams());
    }
}

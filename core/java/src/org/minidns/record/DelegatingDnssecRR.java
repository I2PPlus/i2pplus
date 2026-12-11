/*
 * Copyright 2015-2024 the original author or authors
 *
 * This software is licensed under the Apache License, Version 2.0,
 * the GNU Lesser General Public License version 2 or later ("LGPL")
 * and the WTFPL.
 * You may choose either license to govern your use of this software only
 * upon the condition that you accept all of the terms of either
 * the Apache License 2.0, the LGPL 2.1+ or the WTFPL.
 */
package org.minidns.record;

import org.minidns.constants.DnssecConstants.DigestAlgorithm;
import org.minidns.constants.DnssecConstants.SignatureAlgorithm;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Locale;

/**
 * <p>Abstract base class for DNSSEC delegation records.<br>
 * Provides common functionality for DNSSEC records that delegate
 * trust from parent zones to child zones.
 *
 * @see <a href="https://tools.ietf.org/html/rfc4034#section-5">RFC 4034 § 5</a>
 */
public abstract class DelegatingDnssecRR extends Data {

    /**
     * <p>The key tag value of the DNSKEY RR that validates this signature.
     */
    public final int /* unsigned short */ keyTag;

    /**
     * <p>The cryptographic algorithm used to create the signature. If MiniDNS
     * isn't aware of the signature algorithm, then this field will be
     * <code>null</code>.
     *
     * @see #algorithmByte
     */
    public final SignatureAlgorithm algorithm;

    /**
     * <p>The byte value of the cryptographic algorithm used to create the signature.
     */
    public final byte algorithmByte;

    /**
     * <p>The algorithm used to construct the digest. If MiniDNS
     * isn't aware of the digest algorithm, then this field will be
     * <code>null</code>.
     *
     * @see #digestTypeByte
     */
    public final DigestAlgorithm digestType;

    /**
     * <p>The byte value of algorithm used to construct the digest.
     */
    public final byte digestTypeByte;

    /**
     * <p>The digest build from a DNSKEY.
     */
    protected final byte[] digest;

    /**
     * <p>Reads the key tag, algorithm bytes and digest that DNSSEC records share.
     *
     * @param dis positioned after the fixed fields: a key tag, two algorithm bytes, then the digest
     * @param length the record's total length in bytes, of which the first four are fixed fields
     * @return the four parsed fields, with the digest copied out of the stream
     * @throws IOException if the stream ends before the digest has been read in full
     */
    protected static SharedData parseSharedData(DataInputStream dis, int length) throws IOException {
        int keyTag = dis.readUnsignedShort();
        byte algorithm = dis.readByte();
        byte digestType = dis.readByte();
        byte[] digest = new byte[length - 4];
        if (dis.read(digest) != digest.length) throw new IOException();
        return new SharedData(keyTag, algorithm, digestType, digest);
    }

    /**
     * <p>The fixed fields read out of a delegation record, before it is interpreted.
     */
    protected static final class SharedData {
        /** <p>the key tag */
        final int keyTag;
        /** <p>the algorithm */
        final byte algorithm;
        /** <p>the digest type */
        final byte digestType;
        /** <p>the digest */
        final byte[] digest;

        /**
         * <p>Creates the shared data from its parts.
         *
         * @param keyTag the tag of the key
         * @param algorithm the algorithm of the key
         * @param digestType the type of the digest
         * @param digest the digest itself
         */
        private SharedData(int keyTag, byte algorithm, byte digestType, byte[] digest) {
            this.keyTag = keyTag;
            this.algorithm = algorithm;
            this.digestType = digestType;
            this.digest = digest;
        }
    }

    /**
     * <p>Creates a record from the algorithm enums and the wire bytes they must match.
     *
     * @param keyTag the key tag of the DNSKEY RR that validates this delegation's signature
     * @param algorithm the signature algorithm, or null to derive it from {@code algorithmByte}
     * @param algorithmByte the wire signature algorithm byte, asserted against {@code algorithm}
     * @param digestType the digest algorithm, or null to derive it from {@code digestTypeByte}
     * @param digestTypeByte the wire digest algorithm byte, asserted against {@code digestType}
     * @param digest the DNSKEY digest, which must not be null
     */
    protected DelegatingDnssecRR(int keyTag, SignatureAlgorithm algorithm, byte algorithmByte, DigestAlgorithm digestType, byte digestTypeByte, byte[] digest) {
        this.keyTag = keyTag;

        assert algorithmByte == (algorithm != null ? algorithm.number : algorithmByte);
        this.algorithmByte = algorithmByte;
        this.algorithm = algorithm != null ? algorithm : SignatureAlgorithm.forByte(algorithmByte);

        assert digestTypeByte == (digestType != null ? digestType.value : digestTypeByte);
        this.digestTypeByte = digestTypeByte;
        this.digestType = digestType != null ? digestType : DigestAlgorithm.forByte(digestTypeByte);

        assert digest != null;
        this.digest = digest;
    }

    /**
     * <p>Creates a record from wire algorithm bytes, looking up the matching enums.
     *
     * @param keyTag the key tag of the DNSKEY RR that validates this delegation's signature
     * @param algorithm the raw signature algorithm byte, looked up as {@link SignatureAlgorithm}
     * @param digestType the raw digest algorithm byte, looked up as {@link DigestAlgorithm}
     * @param digest the DNSKEY digest, which must not be null
     */
    protected DelegatingDnssecRR(int keyTag, byte algorithm, byte digestType, byte[] digest) {
        this(keyTag, null, algorithm, null, digestType, digest);
    }

    /**
     * <p>Creates a record from algorithm enums, taking the wire bytes from them.
     *
     * @param keyTag the key tag of the DNSKEY RR that validates this delegation's signature
     * @param algorithm the signature algorithm, whose number supplies the on-the-wire byte
     * @param digestType the digest algorithm, whose value supplies the on-the-wire byte
     * @param digest the DNSKEY digest, which must not be null
     */
    protected DelegatingDnssecRR(int keyTag, SignatureAlgorithm algorithm, DigestAlgorithm digestType, byte[] digest) {
        this(keyTag, algorithm, algorithm.number, digestType, digestType.value, digest);
    }

    /**
     * <p>Creates a record from a signature enum and a raw digest algorithm byte.
     *
     * @param keyTag the key tag of the DNSKEY RR that validates this delegation's signature
     * @param algorithm the signature algorithm, whose number supplies the on-the-wire byte
     * @param digestType the raw digest algorithm byte, the enum being looked up from it
     * @param digest the DNSKEY digest, which must not be null
     */
    protected DelegatingDnssecRR(int keyTag, SignatureAlgorithm algorithm, byte digestType, byte[] digest) {
        this(keyTag, algorithm, algorithm.number, null, digestType, digest);
    }

    /**
     * <p>Writes the key tag, algorithm bytes and digest to the wire.
     */
    @Override
    public void serialize(DataOutputStream dos) throws IOException {
        dos.writeShort(keyTag);
        dos.writeByte(algorithmByte);
        dos.writeByte(digestTypeByte);
        dos.write(digest);
    }

    /**
     * <p>Renders the delegation as key tag, algorithms and digest.
     */
    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder()
                .append(keyTag).append(' ')
                .append(algorithm).append(' ')
                .append(digestType).append(' ')
                .append(new BigInteger(1, digest).toString(16).toUpperCase(Locale.ROOT));
        return sb.toString();
    }

    /** <p>Cache of the digest as a number. */
    private transient BigInteger digestBigIntCache;

    /**
     * <p>Gets the DNSKEY digest as an unsigned big-endian integer.
     *
     * @return the DNSKEY digest as an unsigned big-endian integer, built once and then cached
     */
    public BigInteger getDigestBigInteger() {
        if (digestBigIntCache == null) {
            digestBigIntCache = new BigInteger(1, digest);
        }
        return digestBigIntCache;
    }

    /** <p>Cache of the digest in hex. */
    private transient String digestHexCache;

    /**
     * <p>Gets the DNSKEY digest as upper-case hexadecimal.
     *
     * @return the DNSKEY digest as upper-case hexadecimal without a {@code 0x} prefix or leading
     *         zeroes, built once and then cached
     */
    public String getDigestHex() {
        if (digestHexCache == null) {
            digestHexCache = getDigestBigInteger().toString(16).toUpperCase(Locale.ROOT);
        }
        return digestHexCache;
    }

    /**
     * <p>Compares this record's DNSKEY digest with another byte by byte.
     *
     * @param otherDigest the digest to compare with, element by element, so a null yields false
     * @return true if both digests hold the same bytes in the same order
     */
    public boolean digestEquals(byte[] otherDigest) {
        return Arrays.equals(digest, otherDigest);
    }
}

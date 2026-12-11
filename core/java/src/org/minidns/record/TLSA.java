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

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * <p>DNS TLSA record payload for TLS certificate association.<br>
 * Associates TLS certificates with domain names for DANE-based
 * authentication of TLS services.
 */
public class TLSA extends Data {

        /** <p>Certificate usages by their number on the wire. */
        private static final Map<Byte, CertUsage> CERT_USAGE_LUT = new HashMap<>();

    /**
     * <p>The certificate usage field.
     *
     * @see <a href="https://tools.ietf.org/html/rfc6698#section-2.1.1">RFC 6698 § 2.1.1</a>
     *
     */
    public enum CertUsage {

        /**
         * <p>The given <b>CA</b> certificate (or its public key) MUST be found in at least
         * one PKIX path to the end entity certificate.
         *
         * <p>
         * PKIX-TA(0)
         * </p>
         */
        caConstraint((byte) 0),

        /**
         * <p>The given certificate (or its public key) MUST match the end entity
         * certificate and MUST pass PKIX validation. Note that the requirement to pass
         * PKIX validation is what makes this different from
         * {@link #domainIssuedCertificate}.
         *
         * <p>
         * PKIX-EE(1)
         * </p>
         */
        serviceCertificateConstraint((byte) 1),

        /**
         * <p>The given certificate (or its public key) MUST be used as trust anchor when
         * validating the end entity certificate.
         *
         * <p>
         * DANE-TA(2)
         * </p>
         */
        trustAnchorAssertion((byte) 2),

        /**
         * <p>The given certificate (or its public key) MUST match the end entity
         * certificate. Unlike {@link #serviceCertificateConstraint}, this does not
         * require PKIX validation.
         *
         * <p>
         * DANE-EE(3)
         * </p>
         */
        domainIssuedCertificate((byte) 3),
       ;

        /**
         * <p>The wire value of this certificate usage.
         */
        public final byte byteValue;

        /**
         * <p>Names a usage by its wire number.
         *
         * @param byteValue the number on the wire
         */
        CertUsage(byte byteValue) {
            this.byteValue = byteValue;
            CERT_USAGE_LUT.put(byteValue, this);
        }
    }

    /** <p>Certificate selectors by their number on the wire. */
    private static final Map<Byte, Selector> SELECTOR_LUT = new HashMap<>();

    /**
     * <p>Which part of the server certificate the association data covers.
     */
    public enum Selector {
        /** <p>Full certificate */
        fullCertificate((byte) 0),
        /** <p>Subject public key info */
        subjectPublicKeyInfo((byte) 1),
       ;

        /**
         * <p>The wire value of this selector.
         */
        public final byte byteValue;

        /**
         * <p>Names a selector by its wire number.
         *
         * @param byteValue the number on the wire
         */
        Selector(byte byteValue) {
            this.byteValue = byteValue;
            SELECTOR_LUT.put(byteValue, this);
        }
    }

    /** <p>Data matching types by their number on the wire. */
    private static final Map<Byte, MatchingType> MATCHING_TYPE_LUT = new HashMap<>();

    /**
     * <p>How the certificate association data is hashed before comparison.
     */
    public enum MatchingType {
        /** <p>No hash */
        noHash((byte) 0),
        /** <p>SHA-256 */
        sha256((byte) 1),
        /** <p>SHA-512 */
        sha512((byte) 2),
       ;

        /**
         * <p>The wire value of this matching type.
         */
        public final byte byteValue;

        /**
         * <p>Names a matching type by its wire number.
         *
         * @param byteValue the number on the wire
         */
        MatchingType(byte byteValue) {
            this.byteValue = byteValue;
            MATCHING_TYPE_LUT.put(byteValue, this);
        }
    }

    static {
        // Ensure that the LUTs are initialized.
        CertUsage.values();
        Selector.values();
        MatchingType.values();
    }

    /**
     * <p>The provided association that will be used to match the certificate presented in
     * the TLS handshake.
     */
    public final byte certUsageByte;

    /**
     * <p>The certificate usage this field names.
     */
    public final CertUsage certUsage;

    /**
     * <p>Which part of the TLS certificate presented by the server will be matched against the
     * association data.
     */
    public final byte selectorByte;

    /**
     * <p>The certificate selector this field names.
     */
    public final Selector selector;

    /**
     * <p>How the certificate association is presented.
     */
    public final byte matchingTypeByte;

    /**
     * <p>The matching type this field names.
     */
    public final MatchingType matchingType;

    /**
     * <p>The "certificate association data" to be matched.
     */
    private final byte[] certificateAssociation;

    /**
     * <p>Reads the TLSA record body from the stream.
     *
     * @param dis the stream positioned at the start of the record body
     * @param length the number of bytes the whole record occupies, of which the
     *               first three are the usage, selector and matching type
     * @return the TLSA record read from the stream
     * @throws IOException if the stream ends before the record does
     */
    public static TLSA parse(DataInputStream dis, int length) throws IOException {
        byte certUsage = dis.readByte();
        byte selector = dis.readByte();
        byte matchingType = dis.readByte();
        byte[] certificateAssociation = new byte[length - 3];
        if (dis.read(certificateAssociation) != certificateAssociation.length) throw new IOException();
        return new TLSA(certUsage, selector, matchingType, certificateAssociation);
    }

    /**
     * <p>Create TLSA
     *
     * @param certUsageByte the raw certificate usage field, looked up in the LUT
     * @param selectorByte the raw selector field, looked up in the LUT
     * @param matchingTypeByte the raw matching type field, looked up in the LUT
     * @param certificateAssociation the certificate association data to match
     */
    TLSA(byte certUsageByte, byte selectorByte, byte matchingTypeByte, byte[] certificateAssociation) {
        this.certUsageByte = certUsageByte;
        this.certUsage = CERT_USAGE_LUT.get(certUsageByte);

        this.selectorByte = selectorByte;
        this.selector = SELECTOR_LUT.get(selectorByte);

        this.matchingTypeByte = matchingTypeByte;
        this.matchingType = MATCHING_TYPE_LUT.get(matchingTypeByte);

        this.certificateAssociation = certificateAssociation;
    }

    /**
     * <p>Returns the DNS record type of this record.
     */
    @Override
    public Record.TYPE getType() {
        return Record.TYPE.TLSA;
    }

    /**
     * <p>Writes the three header bytes followed by the association data.
     */
    @Override
    public void serialize(DataOutputStream dos) throws IOException {
        dos.writeByte(certUsageByte);
        dos.writeByte(selectorByte);
        dos.writeByte(matchingTypeByte);
        dos.write(certificateAssociation);
    }

    /**
     * <p>Renders the fields and the association data in hexadecimal.
     */
    @Override
    @SuppressWarnings("UnnecessaryStringBuilder")
    public String toString() {
        return new StringBuilder().append(certUsageByte).append(' ').append(selectorByte).append(' ').append(matchingTypeByte).append(' ').append(new BigInteger(1, certificateAssociation).toString(16)).toString();
    }

    /**
     * <p>The certificate association data held by this record, defensively copied so
     * the caller cannot modify the record's own bytes.
     *
     * @return copy of the certificate association data
     */
    public byte[] getCertificateAssociation() {
        return certificateAssociation.clone();
    }

    /**
     * <p>Compares the certificate association data this record carries against a
     * candidate, byte for byte, for DANE verification.
     *
     * @param otherCertificateAssociation the association data to compare against
     * @return true if the given data matches the certificate association
     */
    public boolean certificateAssociationEquals(byte[] otherCertificateAssociation) {
        return Arrays.equals(certificateAssociation, otherCertificateAssociation);
    }
}

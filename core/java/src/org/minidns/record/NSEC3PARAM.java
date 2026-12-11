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

import org.minidns.record.NSEC3.HashAlgorithm;
import org.minidns.record.Record.TYPE;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.util.Locale;

/**
 * <p>DNS NSEC3PARAM record payload for DNSSEC.<br>
 * Contains parameters used for NSEC3 hash calculations
 * including algorithm, iterations, salt, and flags.
 */
public class NSEC3PARAM extends Data {

    /**
     * <p>The cryptographic hash algorithm used.
     *
     */
    public final HashAlgorithm hashAlgorithm;

    /**
     * <p>The cryptographic hash algorithm used.
     *
     */
    public final byte hashAlgorithmByte;

    /**
     * <p>Reserved flags byte; RFC 5155 requires every bit here to be zero.
     */
    public final byte flags;

    /**
     * <p>The number of iterations the hash algorithm is applied.
     */
    public final int /* unsigned short */ iterations;

    /**
     * <p>The salt appended to the next owner name before hashing.
     */
    private final byte[] salt;

    /**
     * <p>Reads an NSEC3PARAM record from a stream positioned at the start of its body.
     *
     * @param dis the stream positioned at the start of the NSEC3PARAM record body
     * @return the NSEC3PARAM record read from the stream
     * @throws IOException if the stream ends before the salt, or the declared salt
     *                     length is not delivered in full
     */
    public static NSEC3PARAM parse(DataInputStream dis) throws IOException {
        byte hashAlgorithm = dis.readByte();
        byte flags = dis.readByte();
        int iterations = dis.readUnsignedShort();
        int saltLength = dis.readUnsignedByte();
        byte[] salt = new byte[saltLength];
        if (dis.read(salt) != salt.length && salt.length != 0) throw new IOException();
        return new NSEC3PARAM(hashAlgorithm, flags, iterations, salt);
    }

    /**
     * <p>Creates a record from its parts.
     *
     * @param hashAlgorithm the algorithm of the hash
     * @param hashAlgorithmByte the wire value of the algorithm
     * @param flags the flags of the record
     * @param iterations the number of extra hash rounds
     * @param salt the salt of the hash
     */
    private NSEC3PARAM(HashAlgorithm hashAlgorithm, byte hashAlgorithmByte, byte flags, int iterations, byte[] salt) {
        assert hashAlgorithmByte == (hashAlgorithm != null ? hashAlgorithm.value : hashAlgorithmByte);
        this.hashAlgorithmByte = hashAlgorithmByte;
        this.hashAlgorithm = hashAlgorithm != null ? hashAlgorithm : HashAlgorithm.forByte(hashAlgorithmByte);

        this.flags = flags;
        this.iterations = iterations;
        this.salt = salt;
    }

    /**
     * <p>Create NSEC3PARAM
     *
     * @param hashAlgorithm the raw hash algorithm byte, mapped to a HashAlgorithm on the way in
     * @param flags the raw flags byte, whose reserved bits must be zero per RFC 5155
     * @param iterations the number of extra times the hash is applied to the next owner name
     * @param salt the salt prepended to the owner name before each hash
     */
    NSEC3PARAM(byte hashAlgorithm, byte flags, int iterations, byte[] salt) {
        this(null, hashAlgorithm, flags, iterations, salt);
    }

    /**
     * <p>Returns the record type this payload belongs to.
     */
    @Override
    public TYPE getType() {
        return TYPE.NSEC3PARAM;
    }

    /**
     * <p>Writes algorithm, flags, iterations and salt to the stream in wire order.
     */
    @Override
    public void serialize(DataOutputStream dos) throws IOException {
        dos.writeByte(hashAlgorithmByte);
        dos.writeByte(flags);
        dos.writeShort(iterations);
        dos.writeByte(salt.length);
        dos.write(salt);
    }

    /**
     * <p>Renders the four parameters as one space-separated line, with a dash for an empty salt.
     */
    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder()
                .append(hashAlgorithm).append(' ')
                .append(flags).append(' ')
                .append(iterations).append(' ')
                .append(salt.length == 0 ? "-" : new BigInteger(1, salt).toString(16).toUpperCase(Locale.ROOT));
        return sb.toString();
    }

    /**
     * <p>Returns the length of the salt in bytes.
     *
     * @return the salt length in bytes, 0 meaning no salt
     */
    public int getSaltLength() {
        return salt.length;
    }
}

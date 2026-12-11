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

import org.minidns.util.Base64;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/**
 * <p>DNS OPENPGPKEY record payload for OpenPGP public keys.<br>
 * Associates OpenPGP public keys with domain names for
 * secure email and code signing applications.
 */
public class OPENPGPKEY extends Data {

    /** <p>The OpenPGP key packet, as raw bytes. */
    private final byte[] publicKeyPacket;

    /**
     * <p>Parse an OPENPGPKEY record from a data input stream.
     *
     * @param dis the data input stream
     * @param length the record length
     * @return the parsed OPENPGPKEY record
     * @throws IOException if reading fails
     */
    public static OPENPGPKEY parse(DataInputStream dis, int length) throws IOException {
        byte[] publicKeyPacket = new byte[length];
        dis.readFully(publicKeyPacket);
        return new OPENPGPKEY(publicKeyPacket);
    }

    /**
     * <p>Create an OPENPGPKEY record
     *
     * @param publicKeyPacket the public key packet data
     */
    OPENPGPKEY(byte[] publicKeyPacket) {
        this.publicKeyPacket = publicKeyPacket;
    }

    @Override
    public Record.TYPE getType() {
        return Record.TYPE.OPENPGPKEY;
    }

    @Override
    public void serialize(DataOutputStream dos) throws IOException {
        dos.write(publicKeyPacket);
    }

    @Override
    public String toString() {
        return getPublicKeyPacketBase64();
    }

    /** <p>Base64 of the packet, computed once and kept */
    private transient String publicKeyPacketBase64Cache;

    /**
     * <p>Get the public key packet as a Base64-encoded string
     *
     * @return the Base64-encoded public key packet
     */
    public String getPublicKeyPacketBase64() {
        if (publicKeyPacketBase64Cache == null) {
            publicKeyPacketBase64Cache = Base64.encodeToString(publicKeyPacket);
        }
        return publicKeyPacketBase64Cache;
    }

    /**
     * <p>Get the public key packet data
     *
     * @return a copy of the public key packet
     */
    public byte[] getPublicKeyPacket() {
        return publicKeyPacket.clone();
    }
}

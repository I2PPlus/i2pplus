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

import org.minidns.record.Record.TYPE;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * <p>Abstract base class for DNS record data payloads.<br>
 * All DNS record types extend this class to provide their specific
 * data representation and parsing logic.
 */
public abstract class Data {
    /**
     * <p>Constructor for record types; each subclass sets its own fields.
     */

    public Data() {}


    /**
     * <p>The payload type.
     * @return The DNS record type of this payload.
     */
    public abstract TYPE getType();

    /**
     * <p>The internal method used to serialize Data subclasses.
     *
     * @param dos the output stream to serialize to.
     * @throws IOException if an I/O error occurs.
     */
    protected abstract void serialize(DataOutputStream dos) throws IOException;

    /** <p>The record's bytes. */
    private byte[] bytes;

    /** <p>Rebuilds the bytes from the parsed fields. */
    private void setBytes() {
        if (bytes != null) return;

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        try {
            serialize(dos);
        } catch (IOException e) {
            // Should never happen.
            throw new AssertionError(e);
        }
        bytes = baos.toByteArray();
    }

    /**
     * <p>Serialize this record, if that has not been done already, and report the
     * resulting wire size.
     *
     * @return the number of bytes this record serializes to
     */
    public final int length() {
        setBytes();
        return bytes.length;
    }

    /**
     * <p>Write the binary representation to the given OutputStream.
     *
     * @param outputStream the OutputStream to write to.
     * @throws IOException if an I/O error occurs.
     */
    public final void toOutputStream(OutputStream outputStream) throws IOException {
        DataOutputStream dataOutputStream = new DataOutputStream(outputStream);
        toOutputStream(dataOutputStream);
    }

    /**
     * <p>Write the binary representation of this payload to the given {@link DataOutputStream}.
     *
     * @param dos the DataOutputStream to write to.
     * @throws IOException if an I/O error occurs.
     */
    public final void toOutputStream(DataOutputStream dos) throws IOException {
        setBytes();
        dos.write(bytes);
    }

    /**
     * <p>Serialize this record, if that has not been done already, and return a copy
     * of the result so callers cannot mutate the cached bytes.
     *
     * @return the binary representation as a byte array
     */
    public final byte[] toByteArray() {
        setBytes();
        return bytes.clone();
    }

    /** <p>Cache of the computed hash code. */
    private transient Integer hashCodeCache;

    @Override
    public final int hashCode() {
        if (hashCodeCache == null) {
            setBytes();
            hashCodeCache = Arrays.hashCode(bytes);
        }
        return hashCodeCache;
    }

    @Override
    public final boolean equals(Object other) {
        if (!(other instanceof Data)) {
            return false;
        }
        if (other == this) {
            return true;
        }
        Data otherData = (Data) other;
        otherData.setBytes();
        setBytes();

        return Arrays.equals(bytes, otherData.bytes);
    }
}

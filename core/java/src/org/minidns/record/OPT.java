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

import org.minidns.edns.EdnsOption;
import org.minidns.record.Record.TYPE;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * <p>DNS OPT record payload for EDNS0 extensions.<br>
 * Enables extended DNS features and options beyond original DNS protocol.
 * Carries EDNS options and UDP payload size information.
 *
 * @see <a href="https://tools.ietf.org/html/rfc2671">RFC 2671</a>
 */
public class OPT extends Data {

    /**
     * <p>EDNS options this record carries, stored unmodifiable.
     */
    public final List<EdnsOption> variablePart;

    /**
     * <p>Creates an OPT pseudo-record carrying no options.
     */
    public OPT() {
        this(Collections.<EdnsOption>emptyList());
    }

    /**
     * <p>Creates an OPT pseudo-record carrying the given EDNS options.
     *
     * @param variablePart the EDNS options this record carries, stored unmodifiable
     */
    public OPT(List<EdnsOption> variablePart) {
        this.variablePart = Collections.unmodifiableList(variablePart);
    }

    /**
     * <p>Reads the EDNS options from a bounded stretch of the message.
     *
     * @param dis the stream to read the option payload from
     * @param payloadLength the number of option payload bytes the record declares, which bounds the reads
     * @return an OPT record holding the options decoded from the stream
     * @throws IOException if the stream cannot be read, or an option's declared length runs past the payload
     */
    public static OPT parse(DataInputStream dis, int payloadLength) throws IOException {
        List<EdnsOption> variablePart;
        if (payloadLength == 0) {
            variablePart = Collections.emptyList();
        } else {
            int payloadLeft = payloadLength;
            variablePart = new ArrayList<>(4);
            while (payloadLeft > 0) {
                int optionCode = dis.readUnsignedShort();
                int optionLength = dis.readUnsignedShort();
                byte[] optionData = new byte[optionLength];
                dis.read(optionData);
                EdnsOption ednsOption = EdnsOption.parse(optionCode, optionData);
                variablePart.add(ednsOption);
                payloadLeft -= 2 + 2 + optionLength;
                if (payloadLeft < 0) {
                    throw new IOException("Invalid OPT record: payload length mismatch");
                }
            }
        }
        return new OPT(variablePart);
    }

    /**
     * <p>Reports this record as the OPT pseudo-record type.
     */
    @Override
    public TYPE getType() {
        return TYPE.OPT;
    }

    /**
     * <p>Writes each EDNS option to the wire in order.
     */
    @Override
    protected void serialize(DataOutputStream dos) throws IOException {
        for (EdnsOption endsOption : variablePart) {
            endsOption.writeToDos(dos);
        }
    }
}

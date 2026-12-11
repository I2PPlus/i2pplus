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
import org.minidns.dnsname.DnsName;
import org.minidns.record.Record.TYPE;

import java.io.DataOutputStream;
import java.io.IOException;

/**
 * <p>DNS MX (Mail Exchange) record payload.<br>
 * Specifies mail servers responsible for accepting email messages on behalf of a domain.
 */
public class MX extends Data {

    /**
     * <p>The priority of this service. Lower values mean higher priority.
     */
    public final int priority;

    /**
     * <p>The name of the target server.
     */
    public final DnsName target;

    /**
     * <p>The name of the target server.
     *
     * @deprecated use {@link #target} instead.
     */
    @Deprecated public final DnsName name;

    /**
     * <p>Parse an MX record from a stream.
     *
     * @param dis the input stream
     * @param data the raw DNS message data
     * @return the parsed MX record
     * @throws IOException on parse error
     */
    public static MX parse(DataInputStream dis, byte[] data) throws IOException {
        int priority = dis.readUnsignedShort();
        DnsName name = DnsName.parse(dis, data);
        return new MX(priority, name);
    }

    /**
     * <p>Builds a record from a preference and a textual exchanger name.
     * @param priority the MX preference, lower values being tried first
     * @param name the mail exchanger, converted from presentation form
     */
    public MX(int priority, String name) {
        this(priority, DnsName.from(name));
    }

    /**
     * <p>Builds a record from a preference and an exchanger name.
     * @param priority the MX preference, lower values being tried first
     * @param name the mail exchanger that receives the mail
     */
    public MX(int priority, DnsName name) {
        this.priority = priority;
        this.target = name;
        this.name = target;
    }

    /**
     * <p>Writes the preference and exchanger name to the stream.
     */
    @Override
    public void serialize(DataOutputStream dos) throws IOException {
        dos.writeShort(priority);
        target.writeToStream(dos);
    }

    /**
     * <p>Renders the preference and exchanger as presentation text.
     */
    @Override
    public String toString() {
        return priority + " " + target + '.';
    }

    /**
     * <p>Reports the MX record type.
     */
    @Override
    public TYPE getType() {
        return TYPE.MX;
    }
}

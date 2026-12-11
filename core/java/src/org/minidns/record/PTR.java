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

import org.minidns.dnsname.DnsName;
import org.minidns.record.Record.TYPE;

import java.io.DataInputStream;
import java.io.IOException;

/**
 * <p>DNS PTR (Pointer) record payload.<br>
 * Used for reverse DNS lookups, mapping IP addresses to domain names.
 * Functionally similar to CNAME but used for reverse resolution.
 */
public class PTR extends RRWithTarget {

    /**
     * <p>Parse a PTR record from a data stream.
     *
     * @param dis the data input stream
     * @param data the raw DNS message data
     * @return the parsed PTR record
     * @throws IOException if parsing fails
     */
    public static PTR parse(DataInputStream dis, byte[] data) throws IOException {
        DnsName target = DnsName.parse(dis, data);
        return new PTR(target);
    }

    /**
     * <p>Create a PTR record pointing at a domain name given in text form.
     *
     * @param name the domain name
     */
    PTR(String name) {
        this(DnsName.from(name));
    }

    /**
     * <p>Create a PTR record pointing at an already parsed domain name.
     *
     * @param name the domain name
     */
    PTR(DnsName name) {
        super(name);
    }

    @Override
    public TYPE getType() {
        return TYPE.PTR;
    }
}

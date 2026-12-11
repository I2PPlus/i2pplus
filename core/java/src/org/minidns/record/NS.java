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
 * <p>DNS NS (Nameserver) record payload.<br>
 * Delegates a DNS zone to use the given authoritative name servers.
 */
public class NS extends RRWithTarget {

    /**
     * <p>Parses an NS record from the stream.
     *
     * @param dis stream positioned at the start of the NS record data
     * @param data full message data, used to resolve compressed target names
     * @return the parsed NS record
     * @throws IOException if the target name cannot be read from the stream
     */
    public static NS parse(DataInputStream dis, byte[] data) throws IOException {
        DnsName target = DnsName.parse(dis, data);
        return new NS(target);
    }

    /**
     * <p>Creates a record delegating the zone to one name server.
     *
     * @param name the authoritative name server this record delegates the zone to
     */
    public NS(DnsName name) {
        super(name);
    }

    /**
     * <p>Returns TYPE.NS, the type constant for this record.
     */
    @Override
    public TYPE getType() {
        return TYPE.NS;
    }
}

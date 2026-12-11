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
import java.io.DataOutputStream;
import java.io.IOException;

/**
 * <p>DNS SRV (Service) record payload for service discovery.<br>
 * Specifies the location of services for a given domain with priority,
 * weight, and port information for load balancing.
 */
public class SRV extends RRWithTarget implements Comparable<SRV> {

    /**
     * <p>The priority of this service. Lower values mean higher priority.
     */
    public final int priority;

    /**
     * <p>The weight of this service. Services with the same priority should be
     * balanced based on weight.
     */
    public final int weight;

    /**
     * <p>The target port.
     */
    public final int port;

    /**
     * <p>Reads an SRV record body from the stream.
     *
     * @param dis stream positioned at the start of the SRV record fields
     * @param data the whole message being parsed, used to resolve names
     * @return the decoded SRV record
     * @throws IOException if the stream ends early or the target name cannot
     *                     be read
     */
    public static SRV parse(DataInputStream dis, byte[] data)
        throws IOException {
        int priority = dis.readUnsignedShort();
        int weight = dis.readUnsignedShort();
        int port = dis.readUnsignedShort();
        DnsName target = DnsName.parse(dis, data);
        return new SRV(priority, weight, port, target);
    }

    /**
     * <p>Builds an SRV record from a textual target hostname.
     *
     * @param priority lower values are tried first among records of equal weight
     * @param weight relative likelihood of this record among equals
     * @param port the TCP or UDP port the service listens on
     * @param target the hostname the service is reached at
     */
    public SRV(int priority, int weight, int port, String target) {
        this(priority, weight, port, DnsName.from(target));
    }

    /**
     * <p>Builds an SRV record from an already-parsed target hostname.
     *
     * @param priority lower values are tried first among records of equal weight
     * @param weight relative likelihood of this record among equals
     * @param port the TCP or UDP port the service listens on
     * @param target the already-parsed hostname the service is reached at
     */
    public SRV(int priority, int weight, int port, DnsName target) {
        super(target);
        this.priority = priority;
        this.weight = weight;
        this.port = port;
    }

    /**
     * <p>
     * Check if the service is available at this domain. This checks f the target points to the root label. As per RFC
     * 2782 the service is decidedly not available if there is only a single SRV answer pointing to the root label. From
     * RFC 2782:
     *
     * <blockquote>A Target of "." means that the service is decidedly not available at this domain.</blockquote>
     *
     * @return true if the service is available at this domain.
     */
    public boolean isServiceAvailable() {
        return !target.isRootLabel();
    }

    /**
     * <p>Writes the priority, weight, port and target name.
     */
    @Override
    public void serialize(DataOutputStream dos) throws IOException {
        dos.writeShort(priority);
        dos.writeShort(weight);
        dos.writeShort(port);
        super.serialize(dos);
    }

    /**
     * <p>Renders the priority, weight, port and target.
     */
    @Override
    public String toString() {
        return priority + " " + weight + " " + port + " " + target + ".";
    }

    /**
     * <p>Returns the DNS record type of this record.
     */
    @Override
    public TYPE getType() {
        return TYPE.SRV;
    }

    /**
     * <p>Orders by priority first, then by weight, per RFC 2782.
     */
    @Override
    public int compareTo(SRV other) {
        int res = other.priority - this.priority;
        if (res == 0) {
            res = this.weight - other.weight;
        }
        return res;
    }
}
